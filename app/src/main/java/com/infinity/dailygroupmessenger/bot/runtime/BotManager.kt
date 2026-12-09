package com.infinity.dailygroupmessenger.bot.runtime

import android.content.Context
import com.infinity.dailygroupmessenger.bot.data.BotStore
import com.infinity.dailygroupmessenger.bot.model.BotConfig
import com.infinity.dailygroupmessenger.bot.model.BotEngineType
import com.infinity.dailygroupmessenger.bot.model.BotLogLine
import com.infinity.dailygroupmessenger.bot.model.BotRunState
import com.infinity.dailygroupmessenger.bot.model.BotStatus
import com.infinity.dailygroupmessenger.bot.nativeengine.Backoff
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
    private val restartCounts = ConcurrentHashMap<String, Int>()

    /**
     * Test hook: inject fake runners. Production keeps the default factory below, which is why
     * this is `internal` (same module) rather than public API.
     */
    internal var runnerFactory: (BotConfig) -> BotRunner = { bot ->
        when (bot.engine) {
            BotEngineType.PYTHON_SCRIPT -> PythonBotRunner(bot.id)
            BotEngineType.KOTLIN_NATIVE -> NativeBotRunner(bot.id)
        }
    }

    private val _runningCount = MutableStateFlow(0)
    val runningCount: StateFlow<Int> = _runningCount.asStateFlow()

    private val _states = MutableStateFlow<Map<String, BotRunState>>(emptyMap())
    val states: StateFlow<Map<String, BotRunState>> = _states.asStateFlow()

    private val logBuffer = BotLogBuffer()

    fun logsFor(botId: String): StateFlow<List<BotLogLine>> = logBuffer.stream(botId)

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
    internal fun start(bot: BotConfig, workDir: File, context: Context? = null): Boolean {
        if (runners.containsKey(bot.id)) return true
        if (!bot.enabled) {
            logBuffer.log(bot.id, "WARN", "Bot '${bot.name}' is disabled; not starting.")
            return false
        }
        if (bot.engine == BotEngineType.PYTHON_SCRIPT) {
            if (bot.pythonScriptFileName.isNullOrBlank()) {
                logBuffer.log(bot.id, "ERROR", "No .py script imported for '${bot.name}'.")
                return false
            }
        } else {
            if (bot.botToken.isBlank()) {
                logBuffer.log(bot.id, "ERROR", "Bot token is empty; cannot start '${bot.name}'.")
                return false
            }
            if (bot.nativeModule == null) {
                logBuffer.log(bot.id, "ERROR", "No native module selected for '${bot.name}'.")
                return false
            }
        }

        val runner = runnerFactory(bot)
        runner.onTerminated = { handleUnexpectedTermination(context, bot, runner) }
        val previous = stateJobs.remove(bot.id)
        previous?.cancel()
        runners[bot.id] = runner
        _runningCount.value = runners.size
        _states.value = _states.value + (bot.id to runner.status.value.scrubbed())
        stateJobs[bot.id] = managerScope.launch {
            runner.status.collect { state ->
                _states.value = _states.value + (bot.id to state.scrubbed())
            }
        }
        restartCounts.remove(bot.id)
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

    fun stop(botId: String) {
        val runner = synchronized(this) { runners.remove(botId) } ?: return
        runner.onTerminated = null
        restartCounts.remove(botId)
        removeRunner(botId)
        managerScope.launch { runCatching { runner.stop() } }
    }

    fun stopAll() {
        val all = synchronized(this) {
            val copy = runners.values.toList()
            runners.clear()
            copy
        }
        if (all.isEmpty()) {
            _runningCount.value = 0
            return
        }
        all.forEach { it.onTerminated = null }
        restartCounts.clear()
        stateJobs.values.forEach { it.cancel() }
        stateJobs.clear()
        _runningCount.value = 0
        _states.value = emptyMap()
        managerScope.launch {
            all.forEach { runner -> runCatching { runner.stop() } }
        }
    }

    /** Restarts every currently enabled bot (used by the "Start All" UI action). */
    fun startAll(context: Context, bots: List<BotConfig>): Int =
        bots.count { it.enabled && start(context, it) }

    fun notifyNetworkAvailable() {
        runners.values.forEach { runCatching { it.onNetworkAvailable() } }
    }

    private fun handleUnexpectedTermination(context: Context?, bot: BotConfig, runner: BotRunner) {
        if (runners[bot.id] !== runner) return
        val status = runner.status.value
        if (!bot.autoRestartOnCrash || status.lastError?.contains("conflict", ignoreCase = true) == true) {
            logBuffer.log(bot.id, "WARN", "Bot stopped unexpectedly and will not be restarted.")
            removeRunner(bot.id)
            return
        }
        removeRunner(bot.id)
        val attempt = (restartCounts[bot.id] ?: 0) + 1
        restartCounts[bot.id] = attempt
        if (attempt > 5) {
            logBuffer.log(bot.id, "ERROR", "Bot crashed 5 times; auto-restart halted. Check the logs.")
            return
        }
        val delayMs = Backoff.crashDelayMs(attempt)
        logBuffer.log(bot.id, "WARN", "Bot crashed; restarting in ${delayMs / 1_000}s (attempt $attempt/5).")
        if (context == null) {
            logBuffer.log(bot.id, "WARN", "No application context available; auto-restart skipped.")
            return
        }
        managerScope.launch {
            delay(delayMs)
            if (bot.enabled && !runners.containsKey(bot.id)) {
                start(context, bot)
            }
        }
    }

    private fun removeRunner(botId: String) {
        synchronized(this) {
            runners.remove(botId)
            stateJobs.remove(botId)?.cancel()
            _runningCount.value = runners.size
            _states.value = _states.value - botId
        }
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
