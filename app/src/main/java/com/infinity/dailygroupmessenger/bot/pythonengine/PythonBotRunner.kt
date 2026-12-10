package com.infinity.dailygroupmessenger.bot.pythonengine

import com.infinity.dailygroupmessenger.bot.model.BotConfig
import com.infinity.dailygroupmessenger.bot.model.BotRunState
import com.infinity.dailygroupmessenger.bot.model.BotStatus
import com.infinity.dailygroupmessenger.bot.runtime.BotRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * Lifecycle wrapper for a user-supplied Python script running on the embedded interpreter.
 * The blocking `run_bot` call happens on a dedicated IO coroutine; [stop] sets the Python-side
 * stop event and cancels the scope. Scripts that never return cannot be hard-killed in CPython,
 * so the runner marks itself stopped and lets the daemon thread wind down on its own.
 */
class PythonBotRunner(override val botId: String) : BotRunner {

    override var onTerminated: (() -> Unit)? = null

    private val _status = MutableStateFlow(BotRunState(botId = botId))
    override val status: StateFlow<BotRunState> = _status.asStateFlow()

    private var scope: CoroutineScope? = null
    private var job: Job? = null

    @Volatile
    private var stopping = false

    @Volatile
    private var terminated = false

    @Volatile
    private var logSink: (String, String) -> Unit = { _, _ -> }

    private val pythonSink = object : PythonLogSink {
        override fun log(level: String, text: String) {
            this@PythonBotRunner.log(level, text)
        }
    }

    override suspend fun start(
        context: android.content.Context?,
        config: BotConfig,
        workDir: File,
        onLog: (String, String) -> Unit
    ) {
        if (scope != null) return
        logSink = onLog
        val script = File(workDir, "script.py")
        if (!script.exists()) {
            throw IllegalArgumentException("No .py script imported for this bot")
        }
        val ctx = context ?: throw IllegalArgumentException("Context required to start the Python engine")
        PythonRuntimeBridge.ensureStarted(ctx.applicationContext)

        stopping = false
        terminated = false
        updateStatus(BotStatus.STARTING)
        log("INFO", "Starting Python bot '${config.name}' (${script.name}).")

        val env = buildEnv(config, workDir)
        val envJson = buildJsonObject { env.forEach { (key, value) -> put(key, value) } }.toString()

        val supervisor = SupervisorJob()
        val runnerScope = CoroutineScope(supervisor + Dispatchers.IO)
        scope = runnerScope
        job = runnerScope.launch {
            try {
                updateStatus(BotStatus.RUNNING)
                PythonRuntimeBridge.runScript(
                    botId = botId,
                    scriptPath = script.absolutePath,
                    envJson = envJson,
                    workDir = workDir.absolutePath,
                    dataDir = File(workDir, "data").apply { mkdirs() }.absolutePath,
                    extraDir = File(workDir, "extra").apply { mkdirs() }.absolutePath,
                    sink = pythonSink
                )
                if (!stopping) {
                    log("WARN", "Python script returned; bot stopped.")
                    updateStatus(BotStatus.ERROR, "Script exited")
                    finishUnexpectedly()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log("ERROR", "Python error: ${e.message ?: e.javaClass.simpleName}")
                updateStatus(BotStatus.ERROR, e.message ?: e.javaClass.simpleName)
                if (!stopping) finishUnexpectedly()
            }
        }
    }

    override suspend fun stop(timeoutMs: Long) {
        stopping = true
        updateStatus(BotStatus.STOPPING)
        PythonRuntimeBridge.stopScript(botId)
        val current = job
        job = null
        scope = null
        current?.cancel()
        withTimeoutOrNull(timeoutMs.coerceAtLeast(1_000L)) { current?.join() }
        // Stay in STOPPING until the interpreter confirms every thread of this bot is gone.
        val survivors = awaitThreadsGone()
        if (survivors > 0) {
            val msg = "$survivors thread(s) of this bot did not exit (blocked in a native call); " +
                "they are forced out when the call returns."
            log("WARN", msg)
            updateStatus(BotStatus.STOPPED, msg)
        } else {
            updateStatus(BotStatus.STOPPED)
            log("INFO", "Stopped.")
        }
    }

    /** Polls the interpreter until the bot has no live threads or [THREAD_CONFIRM_MS] passed; returns survivors. */
    private suspend fun awaitThreadsGone(): Int {
        val deadline = System.currentTimeMillis() + THREAD_CONFIRM_MS
        var count = PythonRuntimeBridge.liveThreadCount(botId)
        while (count > 0 && System.currentTimeMillis() < deadline) {
            kotlinx.coroutines.delay(200L)
            count = PythonRuntimeBridge.liveThreadCount(botId)
        }
        return count
    }

    override fun onNetworkAvailable() {
        // Python scripts own their networking; nothing to wake up here.
    }

    private fun buildEnv(config: BotConfig, workDir: File): Map<String, String> {
        val env = LinkedHashMap<String, String>()
        env.putAll(config.envVars)
        env["BOT_ID"] = config.id
        env["BOT_NAME"] = config.name
        env["BOT_WORK_DIR"] = workDir.absolutePath
        env["BOT_DATA_DIR"] = File(workDir, "data").apply { mkdirs() }.absolutePath
        env["BOT_EXTRA_DIR"] = File(workDir, "extra").apply { mkdirs() }.absolutePath
        if (config.botToken.isNotBlank() && env["BOT_TOKEN"].isNullOrBlank()) {
            env["BOT_TOKEN"] = config.botToken
        }
        return env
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

    private companion object {
        /** Graceful wait + forced exit + verification in bot_host take about 4-5 s. */
        const val THREAD_CONFIRM_MS = 7_000L
    }
}
