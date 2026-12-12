package com.infinity.dailygroupmessenger.bot.forwarder

/** What the UI (and later chat commands) can ask a running channel forwarder to do. */
interface ForwarderControl {
    /** Queues a backfill; returns a message to show the person. */
    fun submitBackfill(request: BackfillRequest): String

    /** Stops the running backfill and drops queued ones. */
    fun cancelBackfill(): String

    /** Holds live forwarding and any running backfill until resumed. */
    fun setPaused(paused: Boolean): String

    /** Forgets what was already handled for matching sources (all when [source] is blank). */
    fun resetProgress(source: String): String

    /** Plain-text status: sources, pause state, running job, counters. */
    fun statusText(): String

    /** How many join requests are waiting in the configured channel. */
    suspend fun joinsCount(): String

    /** Approves [amount] pending join requests (0 = all) in the background. */
    fun approveJoins(amount: Int): String

    /** Stops the running approval after the current request. */
    fun stopJoins(): String

    /**
     * Runs a chat command (`/fwd …`, `/backfill …`) and returns the reply as Telegram HTML.
     * [posterUsername] is the poster bot the command came through, used for `/fwd target here`.
     */
    suspend fun execute(command: FwdCommand, posterUsername: String = ""): String
}

/** How the queue poster reaches a forwarder running in the same app; null when there is none. */
fun interface ForwarderBridge {
    suspend fun run(commandText: String, posterUsername: String): String?
}
