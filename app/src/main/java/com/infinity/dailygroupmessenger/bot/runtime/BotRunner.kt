package com.infinity.dailygroupmessenger.bot.runtime

import android.content.Context
import com.infinity.dailygroupmessenger.bot.model.BotConfig
import com.infinity.dailygroupmessenger.bot.model.BotRunState
import java.io.File
import kotlinx.coroutines.flow.StateFlow

/** Unified bot runner contract shared by the Python and Kotlin engines. */
interface BotRunner {
    val botId: String
    val status: StateFlow<BotRunState>

    suspend fun start(
        context: android.content.Context?,
        config: BotConfig,
        workDir: File,
        onLog: (String, String) -> Unit
    )

    suspend fun stop(timeoutMs: Long = 5_000L)

    /**
     * Suspends until the runner has fully terminated after [stop] (all work finished / process gone).
     * Default: [stop] already waits, so nothing more to await. Implementations whose [stop] returns
     * early on timeout may override this to wait for the real termination.
     */
    suspend fun awaitStopped() { /* stop() is synchronous by default */ }

    /** Wakes a stalled network call so it reconnects immediately. */
    fun onNetworkAvailable()

    /**
     * Doze keep-alive tick (CPU was just woken by the heartbeat alarm). Implementations may unstick a
     * stalled poller and run overdue wall-clock work. Must return quickly; default runners have no
     * heartbeat work, and heavy work must be launched rather than awaited.
     */
    fun onHeartbeat(nowMs: Long) { /* no heartbeat work */ }

    /** Invoked once when the runner terminates on its own (crash / unrecoverable error). */
    var onTerminated: (() -> Unit)?
}
