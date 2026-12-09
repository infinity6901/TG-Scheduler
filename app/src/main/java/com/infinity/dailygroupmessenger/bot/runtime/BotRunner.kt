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

    /** Wakes a stalled network call so it reconnects immediately. */
    fun onNetworkAvailable()

    /** Invoked once when the runner terminates on its own (crash / unrecoverable error). */
    var onTerminated: (() -> Unit)?
}
