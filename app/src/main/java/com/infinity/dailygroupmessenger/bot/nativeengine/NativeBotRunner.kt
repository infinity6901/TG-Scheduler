package com.infinity.dailygroupmessenger.bot.nativeengine

import com.infinity.dailygroupmessenger.bot.model.BotConfig
import com.infinity.dailygroupmessenger.bot.model.BotRunState
import com.infinity.dailygroupmessenger.bot.model.BotStatus
import com.infinity.dailygroupmessenger.bot.runtime.BotRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * Coroutine lifecycle wrapper for a built-in [NativeBotModule]. Runs the long-poll loop plus a
 * periodic ticker in a dedicated supervisor scope; [stop] cancels both and aborts any in-flight
 * HTTP request instantly.
 */
class NativeBotRunner(override val botId: String) : BotRunner {

    override var onTerminated: (() -> Unit)? = null

    private val _status = MutableStateFlow(BotRunState(botId = botId))
    override val status: StateFlow<BotRunState> = _status.asStateFlow()

    private var client: TelegramBotApiClient? = null
    private var module: NativeBotModule? = null
    private var scope: CoroutineScope? = null
    private var logSink: (String, String) -> Unit = { _, _ -> }
    @Volatile
    private var stopping = false
    @Volatile
    private var terminated = false

    override suspend fun start(
        context: android.content.Context?,
        config: BotConfig,
        workDir: File,
        onLog: (String, String) -> Unit
    ) {
        if (scope != null) return
        logSink = onLog
        if (config.botToken.isBlank()) throw IllegalArgumentException("Bot token is empty")
        val mod = NativeModules.create(config, workDir)
            ?: throw IllegalArgumentException("No native module configured")
        val api = TelegramBotApiClient(config.botToken)
        module = mod
        client = api
        stopping = false
        terminated = false
        updateStatus(BotStatus.STARTING)
        log("INFO", "Starting native bot '${config.name}' (${config.nativeModule}).")

        val job = SupervisorJob()
        val runnerScope = CoroutineScope(job + Dispatchers.IO)
        scope = runnerScope
        runnerScope.launch { pollLoop(mod, api) }
        runnerScope.launch { tickLoop(mod, api) }
    }

    override suspend fun stop(timeoutMs: Long) {
        stopping = true
        updateStatus(BotStatus.STOPPING)
        client?.cancelCurrent()
        val runnerScope = scope
        scope = null
        val job = runnerScope?.coroutineContext?.get(Job)
        job?.cancel()
        withTimeoutOrNull(timeoutMs.coerceAtLeast(1_000L)) { job?.join() }
        updateStatus(BotStatus.STOPPED)
        log("INFO", "Stopped.")
    }

    override fun onNetworkAvailable() {
        client?.cancelCurrent()
    }

    private suspend fun pollLoop(mod: NativeBotModule, api: TelegramBotApiClient) {
        var offset: Long? = null
        var backoff = Backoff.INITIAL_MS
        var consecutiveFailures = 0
        try {
            val me = api.getMe()
            val handle = me.username?.let { "@$it" } ?: me.id.toString()
            log("INFO", "Authenticated with Telegram as $handle.")
            updateStatus(BotStatus.RUNNING)
            mod.onStart(api, ::log)

            while (true) {
                try {
                    val updates = api.getUpdates(offset, timeoutSec = 25, allowedUpdates = mod.allowedUpdates)
                    backoff = Backoff.INITIAL_MS
                    consecutiveFailures = 0
                    if (_status.value.status != BotStatus.RUNNING) updateStatus(BotStatus.RUNNING)
                    for (update in updates) {
                        update.number("update_id")?.let { offset = it + 1 }
                        try {
                            mod.onUpdate(api, update, ::log)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            log("ERROR", "Update handler failed: ${e.message}")
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: TelegramConflictException) {
                    log("ERROR", "409 Conflict: ${e.message}")
                    log("ERROR", "Another instance is polling this bot token. Stopping to avoid a loop.")
                    updateStatus(BotStatus.ERROR, "Conflict: another instance is polling this token")
                    finishUnexpectedly()
                    return
                } catch (e: TelegramRateLimitException) {
                    log("WARN", "Rate limited; waiting ${e.retryAfterSec}s before retrying.")
                    updateStatus(BotStatus.RECONNECTING, "Rate limited")
                    delay(e.retryAfterSec * 1_000L)
                } catch (e: TelegramApiException) {
                    log("ERROR", "Bot API error ${e.code}: ${e.message}")
                    updateStatus(BotStatus.ERROR, e.message)
                    finishUnexpectedly()
                    return
                } catch (e: Exception) {
                    consecutiveFailures++
                    log("WARN", "Polling error: ${e.message ?: e.javaClass.simpleName}. Reconnecting in ${backoff}ms.")
                    updateStatus(BotStatus.RECONNECTING, e.message)
                    delay(backoff)
                    backoff = Backoff.next(backoff)
                    if (consecutiveFailures >= 10) {
                        log("ERROR", "Too many consecutive failures; giving up.")
                        updateStatus(BotStatus.ERROR, e.message)
                        finishUnexpectedly()
                        return
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("ERROR", "Fatal runner error: ${e.message}")
            updateStatus(BotStatus.ERROR, e.message)
            finishUnexpectedly()
        }
    }

    private suspend fun tickLoop(mod: NativeBotModule, api: TelegramBotApiClient) {
        val interval = mod.tickIntervalMs().coerceAtLeast(15_000L)
        try {
            while (true) {
                delay(interval)
                try {
                    mod.onTick(api, ::log)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("WARN", "Tick failed: ${e.message}")
                }
            }
        } catch (e: CancellationException) {
            throw e
        }
    }

    private fun finishUnexpectedly() {
        if (terminated) return
        terminated = true
        if (!stopping) onTerminated?.invoke()
    }

    private fun updateStatus(status: String, error: String? = null) {
        val current = _status.value
        _status.value = current.copy(
            status = status,
            startedAtEpochMs = if (status == BotStatus.RUNNING && current.startedAtEpochMs == null) {
                System.currentTimeMillis()
            } else {
                current.startedAtEpochMs
            },
            lastError = when {
                error != null -> error
                status == BotStatus.RUNNING -> null
                else -> current.lastError
            }
        )
    }

    private fun log(level: String, text: String) {
        _status.value = _status.value.copy(lastLogLine = text)
        runCatching { logSink(level, text) }
    }
}
