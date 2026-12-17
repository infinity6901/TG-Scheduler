package com.infinity.dailygroupmessenger.bot.runtime

import android.content.Context
import com.infinity.dailygroupmessenger.bot.data.BotStore
import com.infinity.dailygroupmessenger.bot.model.BotConfig
import com.infinity.dailygroupmessenger.bot.forwarder.AccountForwarderRunner
import com.infinity.dailygroupmessenger.bot.forwarder.ForwarderBridge
import com.infinity.dailygroupmessenger.bot.forwarder.ForwarderCommands
import com.infinity.dailygroupmessenger.bot.forwarder.ForwarderControl
import com.infinity.dailygroupmessenger.service.BotAlerts
import com.infinity.dailygroupmessenger.bot.model.BotEngineType
import com.infinity.dailygroupmessenger.bot.model.BotLogLine
import com.infinity.dailygroupmessenger.bot.model.BotRunState
import com.infinity.dailygroupmessenger.bot.model.BotStatus
import com.infinity.dailygroupmessenger.bot.nativeengine.NativeBotRunner
import com.infinity.dailygroupmessenger.bot.pythonengine.PythonBotRunner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Process-wide supervisor for hosted bots. Keeps one [BotRunner] per bot, mirrors every runner's
 * [BotRunState] into a single map for the UI, and owns the shared log buffers.
 */
object BotManager {

    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runners = ConcurrentHashMap<String, BotRunner>()
    private val stateJobs = ConcurrentHashMap<String, Job>()
    /** Crash history per bot. Only a user-initiated start/stop clears it, never an auto-restart. */
    private val crashBackoffs = ConcurrentHashMap<String, CrashBackoff>()
    private val restartCounts = ConcurrentHashMap<String, Int>()

    /** Bots waiting out a crash-restart delay. They still count as running so the host service stays up. */
    private val pendingRestarts = ConcurrentHashMap<String, Job>()

    /** The queued/running `runner.start()` job per bot; [stop] cancels it so a late start never launches. */
    private val startJobs = ConcurrentHashMap<String, Job>()

    /**
     * Tail of the per-bot start/stop chain. Every start or stop body first waits for the previous one
     * of the same bot, so lifecycle operations of one bot never overlap and always run in request order.
     */
    private val lifecycleTails = ConcurrentHashMap<String, Job>()

    /** Runs [body] after every earlier lifecycle operation of [botId]. Call under `synchronized(this)`. */
    private fun enqueueLifecycle(botId: String, body: suspend () -> Unit): Job {
        var prev: Job? = lifecycleTails[botId]
        val job = managerScope.launch {
            prev?.join()
            prev = null // do not retain the whole history of earlier jobs
            body()
        }
        lifecycleTails[botId] = job
        job.invokeOnCompletion { lifecycleTails.remove(botId, job) }
        return job
    }

    /** Test hook: shorter delays / different limits. */
    internal var backoffFactory: () -> CrashBackoff = { CrashBackoff() }

    /**
     * Test hook: inject fake runners. Production keeps the default factory below, which is why
     * this is `internal` (same module) rather than public API.
     */
    internal var runnerFactory: (BotConfig) -> BotRunner = { bot ->
        when (bot.engine) {
            BotEngineType.PYTHON_SCRIPT -> PythonBotRunner(bot.id)
            BotEngineType.KOTLIN_NATIVE -> NativeBotRunner(bot.id)
            BotEngineType.ACCOUNT_FORWARDER, BotEngineType.SAVED_MESSAGES_SHARER -> AccountForwarderRunner(bot.id)
        }
    }

    private val _runningCount = MutableStateFlow(0)
    val runningCount: StateFlow<Int> = _runningCount.asStateFlow()

    private val _states = MutableStateFlow<Map<String, BotRunState>>(emptyMap())
    val states: StateFlow<Map<String, BotRunState>> = _states.asStateFlow()

    private val logBuffer = BotLogBuffer()

    fun logsFor(botId: String): StateFlow<List<BotLogLine>> = logBuffer.stream(botId)

    /** Control surface of a running channel forwarder, or null when that bot is not running one. */
    fun forwarderControl(botId: String): ForwarderControl? = runners[botId] as? ForwarderControl

    /**
     * Lets a queue poster's admin DM drive a running channel forwarder (`/fwd`, `/backfill`). With several
     * forwarders running, the poster must name one (see [runForwarderCommand]); none is picked arbitrarily.
     */
    val forwarderBridge: ForwarderBridge = ForwarderBridge { text, posterUsername ->
        runForwarderCommand(text, posterUsername, "")
    }

    /**
     * Executes a forwarder chat command. [forwarderBotId] is the poster's `forwarderBotId` module config
     * key: when set, only that bot is addressed; when blank and exactly one forwarder runs it is used;
     * when blank and several run, a reply asks the admin to set the key. Returns null when no forwarder runs.
     */
    suspend fun runForwarderCommand(text: String, posterUsername: String, forwarderBotId: String = ""): String? {
        val wanted = forwarderBotId.trim()
        val control: ForwarderControl = if (wanted.isNotEmpty()) {
            runners[wanted] as? ForwarderControl
                ?: return "The configured forwarder bot is not running. Start it, or fix the poster's forwarderBotId setting."
        } else {
            val all = runners.values.filterIsInstance<ForwarderControl>()
            when (all.size) {
                0 -> return null
                1 -> all[0]
                else -> return "Several forwarders are running. Set the queue poster's module config key " +
                    "forwarderBotId to the id of the forwarder bot this poster may control."
            }
        }
        return control.execute(ForwarderCommands.parse(text), posterUsername)
    }

    /** Persisted log text (current + rotated file) for export; empty until the bot ran at least once. */
    fun logFileText(botId: String): String = logBuffer.file?.read(botId).orEmpty()

    private fun BotRunState.withRestarts(botId: String): BotRunState = copy(restarts = restartCounts[botId] ?: 0)

    fun clearLogs(botId: String) = logBuffer.clear(botId)

    fun isRunning(botId: String): Boolean = runners.containsKey(botId)

    fun stateFor(botId: String): BotRunState? = _states.value[botId]

    /**
     * Starts an enabled bot. Returns false when the config cannot run (missing token/module or an
     * engine unavailable in this build) — the reason is written to the bot's log buffer.
     */
    @Synchronized
    fun start(context: Context, bot: BotConfig): Boolean =
        start(bot, BotStore(context).workspaceDir(bot.id), context)

    /**
     * Test-friendly core: starts [bot] in [workDir]. [context] is forwarded to the runner and may be
     * null when a test's fake runner does not touch it.
     */
    @Synchronized
    internal fun start(bot: BotConfig, workDir: File, context: Context? = null): Boolean =
        startInternal(bot, workDir, context, userInitiated = true)

    @Synchronized
    private fun startInternal(bot: BotConfig, workDir: File, context: Context?, userInitiated: Boolean): Boolean {
        if (userInitiated) {
            // A manual start supersedes a pending auto-restart and wipes the crash history.
            pendingRestarts.remove(bot.id)?.cancel()
            crashBackoffs.remove(bot.id)
            restartCounts.remove(bot.id)
            publishRunningCount()
        }
        if (context != null && logBuffer.file == null) {
            logBuffer.file = BotLogFile(File(context.applicationContext.filesDir, "bot_logs"))
        }
        if (runners.containsKey(bot.id)) return true
        if (!bot.enabled) {
            logBuffer.log(bot.id, "WARN", "Bot '${bot.name}' is disabled; not starting.")
            return false
        }
        if (!hasValidEngineConfiguration(bot)) return false

        val runner = runnerFactory(bot)
        runner.onTerminated = { handleUnexpectedTermination(context, bot, workDir, runner) }
        val previous = stateJobs.remove(bot.id)
        previous?.cancel()
        runners[bot.id] = runner
        publishRunningCount()
        _states.value = _states.value + (bot.id to runner.status.value.withRestarts(bot.id).scrubbed())
        stateJobs[bot.id] = managerScope.launch {
            runner.status.collect { state ->
                _states.value = _states.value + (bot.id to state.withRestarts(bot.id).scrubbed())
            }
        }
        logBuffer.log(
            bot.id,
            "INFO",
            if (bot.engine == BotEngineType.PYTHON_SCRIPT) {
                "Launching Python bot '${bot.name}'."
            } else {
                "Launching native bot '${bot.name}'."
            }
        )

        startJobs[bot.id] = enqueueLifecycle(bot.id) {
            // Stop() removes the runner (and cancels this job) before it ran: never start a stopped bot.
            if (runners[bot.id] !== runner) return@enqueueLifecycle
            try {
                runner.start(context, bot, workDir) { level, message ->
                    logBuffer.log(bot.id, level, message)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logBuffer.log(bot.id, "ERROR", "Start failed: ${e.message}")
                synchronized(this@BotManager) { if (runners[bot.id] === runner) removeRunner(bot.id) }
            }
        }
        return true
    }

    private fun hasValidEngineConfiguration(bot: BotConfig): Boolean {
        return when (bot.engine) {
            BotEngineType.PYTHON_SCRIPT -> {
                if (bot.pythonScriptFileName.isNullOrBlank()) {
                    logBuffer.log(bot.id, "ERROR", "No .py script imported for '${bot.name}'.")
                    false
                } else true
            }
            BotEngineType.KOTLIN_NATIVE -> {
                when {
                    bot.botToken.isBlank() -> {
                        logBuffer.log(bot.id, "ERROR", "Bot token is empty; cannot start '${bot.name}'.")
                        false
                    }
                    bot.nativeModule == null -> {
                        logBuffer.log(bot.id, "ERROR", "No native module selected for '${bot.name}'.")
                        false
                    }
                    else -> true
                }
            }
            BotEngineType.ACCOUNT_FORWARDER, BotEngineType.SAVED_MESSAGES_SHARER -> true
        }
    }

    fun stop(botId: String) {
        stopRunner(botId)
    }

    /**
     * Stops [botId] and suspends until its runner has actually terminated. A pending (not yet started)
     * start is cancelled, so the bot never comes up after this returns.
     */
    suspend fun stopAndJoin(botId: String) {
        stopRunner(botId)?.join()
    }

    /** Removes the runner, cancels its pending start and queues the real stop. Returns the stop job. */
    private fun stopRunner(botId: String): Job? {
        val (runner, stopJob) = synchronized(this) {
            pendingRestarts.remove(botId)?.cancel()
            crashBackoffs.remove(botId)
            val removed = runners.remove(botId)
            val job = removed?.let { r ->
                r.onTerminated = null
                startJobs.remove(botId)?.cancel()
                enqueueLifecycle(botId) {
                    runCatching { r.stop() }
                    runCatching { r.awaitStopped() }
                }
            }
            removed to job
        }
        if (runner == null) {
            // Nothing running, but a waiting restart or a stale Error entry may need clearing.
            synchronized(this) {
                publishRunningCount()
                _states.value = _states.value - botId
            }
            return null
        }
        removeRunner(botId)
        return stopJob
    }

    fun stopAll() {
        synchronized(this) {
            val copy = runners.entries.toList()
            runners.clear()
            pendingRestarts.values.forEach { it.cancel() }
            pendingRestarts.clear()
            crashBackoffs.clear()
            copy.forEach { (id, r) ->
                r.onTerminated = null
                startJobs.remove(id)?.cancel()
                enqueueLifecycle(id) {
                    runCatching { r.stop() }
                    runCatching { r.awaitStopped() }
                }
            }
        }
        stateJobs.values.forEach { it.cancel() }
        stateJobs.clear()
        synchronized(this) {
            publishRunningCount()
            _states.value = emptyMap()
        }
    }

    /** Restarts every currently enabled bot (used by the "Start All" UI action). */
    fun startAll(context: Context, bots: List<BotConfig>): Int =
        bots.count { it.enabled && start(context, it) }

    /** Called by the heartbeat alarm: lets every running bot self-check after a possible CPU deep sleep. */
    fun onHeartbeat(nowMs: Long = System.currentTimeMillis()) {
        runners.values.forEach { runCatching { it.onHeartbeat(nowMs) } }
    }

    fun notifyNetworkAvailable() {
        runners.values.forEach { runCatching { it.onNetworkAvailable() } }
    }

    private fun handleUnexpectedTermination(context: Context?, bot: BotConfig, workDir: File, runner: BotRunner) {
        synchronized(this) {
            if (runners[bot.id] !== runner) return
            val status = runner.status.value
            val conflict = status.lastError?.contains("conflict", ignoreCase = true) == true
            if (shouldStopRestarting(bot, status, conflict)) {
                finishWithoutRestart(context, bot, status, conflict)
                return
            }

            val backoff = crashBackoffs.getOrPut(bot.id) { backoffFactory() }
            val delayMs = backoff.onCrash()
            if (delayMs == null) {
                finishAfterRestartLimit(context, bot, status)
                return
            }

            queueRestart(context, bot, workDir, status, delayMs)
        }
    }

    private fun shouldStopRestarting(bot: BotConfig, status: BotRunState, conflict: Boolean): Boolean =
        !bot.autoRestartOnCrash || status.fatal || conflict

    private fun finishWithoutRestart(
        context: Context?,
        bot: BotConfig,
        status: BotRunState,
        conflict: Boolean
    ) {
        logBuffer.log(bot.id, "WARN", "Bot stopped unexpectedly and will not be restarted.")
        removeRunner(bot.id)
        if (status.fatal || conflict) {
            _states.value = _states.value + (bot.id to status.copy(status = BotStatus.ERROR).scrubbed())
            context?.let { BotAlerts.notifyStopped(it.applicationContext, bot.id, bot.name, status.lastError) }
        }
    }

    private fun finishAfterRestartLimit(context: Context?, bot: BotConfig, status: BotRunState) {
        val reason = "Auto-restart halted after repeated crashes"
        logBuffer.log(bot.id, "ERROR", "Bot crashed too many times; auto-restart halted. Check the logs.")
        removeRunner(bot.id)
        _states.value = _states.value + (bot.id to status.copy(status = BotStatus.ERROR, lastError = reason).scrubbed())
        context?.let { BotAlerts.notifyStopped(it.applicationContext, bot.id, bot.name, reason) }
    }

    private fun queueRestart(context: Context?, bot: BotConfig, workDir: File, status: BotRunState, delayMs: Long) {
        logBuffer.log(bot.id, "WARN", "Bot crashed; restarting in ${delayMs / 1_000.0}s.")
        // Register before the runner disappears, so the running count never briefly reaches zero.
        val restart = managerScope.launch {
            delay(delayMs)
            synchronized(this@BotManager) {
                if (pendingRestarts[bot.id] !== coroutineContext[Job]) return@launch
                pendingRestarts.remove(bot.id)
            }
            if (bot.enabled) {
                startInternal(bot, workDir, context, userInitiated = false)
            } else {
                synchronized(this@BotManager) {
                    publishRunningCount()
                    _states.value = _states.value - bot.id
                }
            }
        }
        pendingRestarts[bot.id] = restart
        removeRunner(bot.id)
        restartCounts.merge(bot.id, 1) { a, b -> a + b }
        _states.value = _states.value + (bot.id to BotRunState(
            botId = bot.id,
            status = BotStatus.RECONNECTING,
            lastError = status.lastError
        ).withRestarts(bot.id).scrubbed())
    }

    private fun removeRunner(botId: String) {
        synchronized(this) {
            runners.remove(botId)
            stateJobs.remove(botId)?.cancel()
            publishRunningCount()
            _states.value = _states.value - botId
        }
    }

    private fun publishRunningCount() {
        _runningCount.value = runners.size + pendingRestarts.size
    }

    fun statusSummary(): String {
        if (_runningCount.value == 0) return "Idle"
        val running = _states.value.values.count { it.status == BotStatus.RUNNING }
        return "${_runningCount.value} bot(s) · $running running"
    }
}

private fun BotRunState.scrubbed(): BotRunState = copy(
    lastError = lastError?.let(TokenScrubber::scrub),
    lastLogLine = lastLogLine?.let(TokenScrubber::scrub)
)
