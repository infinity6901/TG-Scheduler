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
     * forwarders running, the first one answers.
     */
    val forwarderBridge: ForwarderBridge = ForwarderBridge { text, posterUsername ->
        runners.values.filterIsInstance<ForwarderControl>().firstOrNull()
            ?.execute(ForwarderCommands.parse(text), posterUsername)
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

        managerScope.launch {
            try {
                runner.start(context, bot, workDir) { level, message ->
                    logBuffer.log(bot.id, level, message)
                }
            } catch (e: Exception) {
                logBuffer.log(bot.id, "ERROR", "Start failed: ${e.message}")
                removeRunner(bot.id)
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
        val runner = synchronized(this) {
            pendingRestarts.remove(botId)?.cancel()
            crashBackoffs.remove(botId)
            runners.remove(botId)
        }
        if (runner == null) {
            // Nothing running, but a waiting restart or a stale Error entry may need clearing.
            synchronized(this) {
                publishRunningCount()
                _states.value = _states.value - botId
            }
            return
        }
        runner.onTerminated = null
        removeRunner(botId)
        managerScope.launch { runCatching { runner.stop() } }
    }

    fun stopAll() {
        val all = synchronized(this) {
            val copy = runners.values.toList()
            runners.clear()
            pendingRestarts.values.forEach { it.cancel() }
            pendingRestarts.clear()
            crashBackoffs.clear()
            copy
        }
        all.forEach { it.onTerminated = null }
        stateJobs.values.forEach { it.cancel() }
        stateJobs.clear()
        synchronized(this) {
            publishRunningCount()
            _states.value = emptyMap()
        }
        if (all.isEmpty()) return
        managerScope.launch {
            all.forEach { runner -> runCatching { runner.stop() } }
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
