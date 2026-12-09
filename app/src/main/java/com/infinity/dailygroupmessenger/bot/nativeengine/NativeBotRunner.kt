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
import kotlinx.coroutines.channels.Channel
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

    /** Signalled when connectivity returns, so a backoff wait ends early instead of running out. */
    private val networkWake = Channel<Unit>(Channel.CONFLATED)

    private var client: TelegramBotApiClient? = null
    private var module: NativeBotModule? = null
    private var scope: CoroutineScope? = null
    private var logSink: (String, String) -> Unit = { _, _ -> }
    /** Wall-clock time the last `getUpdates` cycle completed (or the runner started). */
    @Volatile
    private var lastPollMs: Long = 0L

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
        lastPollMs = System.currentTimeMillis()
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
        networkWake.trySend(Unit)
        client?.cancelCurrent()
    }

    /**
     * Doze keep-alive: if no poll cycle finished for [STALL_THRESHOLD_MS] (socket stuck after a CPU deep
     * sleep or a silent network change), abort the in-flight call and wake any backoff wait so the loop
     * reconnects now. Also lets the module run overdue wall-clock work.
     */
    override fun onHeartbeat(nowMs: Long) {
        val state = _status.value.status
        if (stopping || state == BotStatus.STOPPED || state == BotStatus.STOPPING || state == BotStatus.ERROR) return
        if (isPollStalled(nowMs, lastPollMs, STALL_THRESHOLD_MS)) {
            log("WARN", "Heartbeat: no poll cycle for ${(nowMs - lastPollMs) / 1_000}s; reconnecting.")
            lastPollMs = nowMs // give the reconnect a full window before flagging again
            onNetworkAvailable()
        }
        val mod = module ?: return
        val api = client ?: return
        val runnerScope = scope ?: return
        runnerScope.launch {
            try {
                mod.onHeartbeat(api, ::log, nowMs)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("WARN", "Heartbeat task failed: ${e.message}")
            }
        }
    }

    /** Waits [ms] or until the network comes back, whichever is first. */
    private suspend fun waitBackoff(ms: Long) {
        withTimeoutOrNull(ms) { networkWake.receive() }
    }

    private suspend fun pollLoop(mod: NativeBotModule, api: TelegramBotApiClient) {
        var offset: Long? = null
        var backoff = Backoff.INITIAL_MS
        try {
            try {
                val me = api.getMe()
                val handle = me.username?.let { "@$it" } ?: me.id.toString()
                log("INFO", "Authenticated with Telegram as $handle.")
                updateStatus(BotStatus.RUNNING)
            } catch (e: CancellationException) {
                throw e
            } catch (e: TelegramApiException) {
                if (e.code in 400..499) {
                    // Invalid / revoked token etc.: restarting cannot fix this.
                    log("ERROR", "Bot API error ${e.code}: ${e.message}")
                    updateStatus(BotStatus.ERROR, e.message, fatal = true)
                    finishUnexpectedly()
                    return
                }
                log("WARN", "Telegram unavailable (${e.message}); polling loop will keep retrying.")
                updateStatus(BotStatus.RECONNECTING, e.message)
            } catch (e: Exception) {
                // Offline at start (e.g. right after boot): the poll loop reconnects with backoff.
                log("WARN", "Cannot reach Telegram yet (${e.message ?: e.javaClass.simpleName}); will keep retrying.")
                updateStatus(BotStatus.RECONNECTING, e.message)
            }
            mod.onStart(api, ::log)

            while (true) {
                try {
                    val updates = api.getUpdates(offset, timeoutSec = 25, allowedUpdates = mod.allowedUpdates)
                    backoff = Backoff.INITIAL_MS
                    lastPollMs = System.currentTimeMillis()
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
                    updateStatus(BotStatus.ERROR, "Conflict: another instance is polling this token", fatal = true)
                    finishUnexpectedly()
                    return
                } catch (e: TelegramRateLimitException) {
                    log("WARN", "Rate limited; waiting ${e.retryAfterSec}s before retrying.")
                    updateStatus(BotStatus.RECONNECTING, "Rate limited")
                    delay(e.retryAfterSec * 1_000L) // Telegram-mandated wait: a network change must not cut it short
                } catch (e: TelegramApiException) {
                    if (e.code in 400..499) {
                        log("ERROR", "Bot API error ${e.code}: ${e.message}")
                        updateStatus(BotStatus.ERROR, e.message, fatal = true)
                        finishUnexpectedly()
                        return
                    }
                    backoff = reconnectWait(e, backoff) // 5xx: Telegram-side hiccup, retry
                } catch (e: Exception) {
                    // Network trouble never ends the bot: keep retrying (2s..30s) and wake on connectivity.
                    backoff = reconnectWait(e, backoff)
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

    private suspend fun reconnectWait(e: Exception, backoff: Long): Long {
        log("WARN", "Polling error: ${e.message ?: e.javaClass.simpleName}. Reconnecting in ${backoff}ms.")
        updateStatus(BotStatus.RECONNECTING, e.message)
        waitBackoff(backoff)
        return Backoff.next(backoff)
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

    private fun updateStatus(status: String, error: String? = null, fatal: Boolean = false) {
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
            },
            fatal = fatal
        )
    }

    private fun log(level: String, text: String) {
        _status.value = _status.value.copy(lastLogLine = text)
        runCatching { logSink(level, text) }
    }

    companion object {
        /** A healthy long-poll cycle takes at most ~25s (getUpdates timeout) + processing. */
        const val STALL_THRESHOLD_MS = 60_000L

        /** True when the last completed poll cycle is older than [thresholdMs]. */
        fun isPollStalled(nowMs: Long, lastPollMs: Long, thresholdMs: Long): Boolean =
            nowMs - lastPollMs > thresholdMs
    }
}
