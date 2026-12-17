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

    /** True while update handlers run: the poll loop is busy, not stalled, so the heartbeat must not abort calls. */
    @Volatile
    private var handlingUpdates = false

    /** Consecutive handler failures per update id (bounded retry before the update is skipped). */
    private val handlerFailures = HashMap<Long, Int>()

    private val lifecycleLock = Any()

    /** True once [start] ran at least once on this instance. */
    private var everStarted = false

    /** A [stop] arrived before any start: the queued start must not launch the bot afterwards. */
    private var stoppedBeforeStart = false

    @Volatile
    private var lastJob: Job? = null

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
        logSink = onLog
        require(config.botToken.isNotBlank()) { "Bot token is empty" }
        // Build the module outside the lock (it may touch the disk), then commit atomically against stop().
        val mod = NativeModules.create(config, workDir)
            ?: throw IllegalArgumentException("No native module configured")
        val api = TelegramBotApiClient(config.botToken)
        synchronized(lifecycleLock) {
            if (scope != null) return
            if (stoppedBeforeStart) {
                // Stop was requested before this (queued) start ran: honour it instead of resetting the flag.
                stoppedBeforeStart = false
                log("INFO", "Start skipped: stop was requested before the bot started.")
                return
            }
            everStarted = true
            module = mod
            client = api
            stopping = false
            terminated = false
            handlingUpdates = false
            lastPollMs = System.currentTimeMillis()
            updateStatus(BotStatus.STARTING)
            log("INFO", "Starting native bot '${config.name}' (${config.nativeModule}).")

            val job = SupervisorJob()
            val runnerScope = CoroutineScope(job + Dispatchers.IO)
            scope = runnerScope
            lastJob = job
            runnerScope.launch { pollLoop(mod, api) }
            runnerScope.launch { tickLoop(mod, api) }
        }
    }

    override suspend fun stop(timeoutMs: Long) {
        val runnerScope: CoroutineScope? = synchronized(lifecycleLock) {
            stopping = true
            if (!everStarted) stoppedBeforeStart = true
            val current = scope
            scope = null
            current
        }
        updateStatus(BotStatus.STOPPING)
        client?.cancelAll()
        val job = runnerScope?.coroutineContext?.get(Job)
        job?.cancel()
        withTimeoutOrNull(timeoutMs.coerceAtLeast(1_000L)) { job?.join() }
        updateStatus(BotStatus.STOPPED)
        log("INFO", "Stopped.")
    }

    override suspend fun awaitStopped() {
        lastJob?.join()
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
        if (!handlingUpdates && isPollStalled(nowMs, lastPollMs, STALL_THRESHOLD_MS)) {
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
        try {
            if (!authenticate(api)) return
            mod.onStart(api, ::log)
            var state = PollState(offset = null, backoffMs = Backoff.INITIAL_MS)
            while (true) state = pollCycle(mod, api, state) ?: return
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("ERROR", "Fatal runner error: ${e.message}")
            updateStatus(BotStatus.ERROR, e.message)
            finishUnexpectedly()
        }
    }

    private suspend fun authenticate(api: TelegramBotApiClient): Boolean {
        try {
            val me = api.getMe()
            val handle = me.username?.let { "@$it" } ?: me.id.toString()
            log("INFO", "Authenticated with Telegram as $handle.")
            updateStatus(BotStatus.RUNNING)
        } catch (e: CancellationException) {
            throw e
        } catch (e: TelegramApiException) {
            if (e.code in 400..499) {
                log("ERROR", "Bot API error ${e.code}: ${e.message}")
                updateStatus(BotStatus.ERROR, e.message, fatal = true)
                finishUnexpectedly()
                return false
            }
            log("WARN", "Telegram unavailable (${e.message}); polling loop will keep retrying.")
            updateStatus(BotStatus.RECONNECTING, e.message)
        } catch (e: Exception) {
            log("WARN", "Cannot reach Telegram yet (${e.message ?: e.javaClass.simpleName}); will keep retrying.")
            updateStatus(BotStatus.RECONNECTING, e.message)
        }
        return true
    }

    private data class PollState(val offset: Long?, val backoffMs: Long)

    private suspend fun pollCycle(mod: NativeBotModule, api: TelegramBotApiClient, state: PollState): PollState? {
        try {
            val updates = api.getUpdates(state.offset, timeoutSec = 25, allowedUpdates = mod.allowedUpdates)
            lastPollMs = System.currentTimeMillis()
            if (_status.value.status != BotStatus.RUNNING) updateStatus(BotStatus.RUNNING)
            return PollState(processUpdates(mod, api, updates, state.offset), Backoff.INITIAL_MS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: TelegramConflictException) {
            handlePollingConflict(e)
            return null
        } catch (e: TelegramRateLimitException) {
            waitForRateLimit(e)
            return state
        } catch (e: TelegramApiException) {
            if (e.code in 400..499) {
                log("ERROR", "Bot API error ${e.code}: ${e.message}")
                updateStatus(BotStatus.ERROR, e.message, fatal = true)
                finishUnexpectedly()
                return null
            }
            return state.copy(backoffMs = reconnectWait(e, state.backoffMs))
        } catch (e: Exception) {
            return state.copy(backoffMs = reconnectWait(e, state.backoffMs))
        }
    }

    internal suspend fun processUpdates(
        mod: NativeBotModule,
        api: TelegramBotApiClient,
        updates: List<kotlinx.serialization.json.JsonObject>,
        initialOffset: Long?
    ): Long? {
        var offset = initialOffset
        handlingUpdates = true
        try {
            for (update in updates) {
                val id = update.number("update_id")
                lastPollMs = System.currentTimeMillis() // handlers may be slow (e.g. delayed posts): still alive
                try {
                    mod.onUpdate(api, update, ::log)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (id == null) {
                        log("ERROR", "Update handler failed (no update_id, skipped): ${e.message}")
                    } else {
                        val failures = (handlerFailures[id] ?: 0) + 1
                        if (failures >= MAX_HANDLER_ATTEMPTS) {
                            handlerFailures.remove(id)
                            log("ERROR", "Update $id failed $failures times; giving up and skipping it: ${e.message}")
                            offset = id + 1
                        } else {
                            handlerFailures[id] = failures
                            log("WARN", "Update $id handler failed (attempt $failures/$MAX_HANDLER_ATTEMPTS), will retry: ${e.message}")
                            // Do not acknowledge it (nor anything after it): it is fetched again next cycle.
                            offset = id
                            delay(HANDLER_RETRY_DELAY_MS)
                            return offset
                        }
                        continue
                    }
                }
                if (id != null) {
                    handlerFailures.remove(id)
                    offset = id + 1
                }
            }
        } finally {
            handlingUpdates = false
            lastPollMs = System.currentTimeMillis()
        }
        return offset
    }

    private fun handlePollingConflict(error: TelegramConflictException) {
        log("ERROR", "409 Conflict: ${error.message}")
        log("ERROR", "Another instance is polling this bot token. Stopping to avoid a loop.")
        updateStatus(BotStatus.ERROR, "Conflict: another instance is polling this token", fatal = true)
        finishUnexpectedly()
    }

    private suspend fun waitForRateLimit(error: TelegramRateLimitException) {
        log("WARN", "Rate limited; waiting ${error.retryAfterSec}s before retrying.")
        updateStatus(BotStatus.RECONNECTING, "Rate limited")
        delay(error.retryAfterSec * 1_000L)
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

        /** A failing update is retried this many times in total before it is skipped with an ERROR log. */
        const val MAX_HANDLER_ATTEMPTS = 3
        const val HANDLER_RETRY_DELAY_MS = 1_000L

        /** True when the last completed poll cycle is older than [thresholdMs]. */
        fun isPollStalled(nowMs: Long, lastPollMs: Long, thresholdMs: Long): Boolean =
            nowMs - lastPollMs > thresholdMs
    }
}
