package com.infinity.dailygroupmessenger.bot.nativeengine

import kotlinx.serialization.json.JsonObject
import java.io.File

/**
 * A built-in Kotlin bot module. Implementations are stateless with respect to Android and only
 * interact with Telegram through [TelegramBotApiClient]; the surrounding [NativeBotRunner] owns
 * lifecycle, cancellation and reconnection.
 */
interface NativeBotModule {
    /** Update kinds this module cares about (passed to `getUpdates.allowed_updates`). */
    val allowedUpdates: List<String>

    fun onStart(client: TelegramBotApiClient, log: (String, String) -> Unit) {}

    suspend fun onUpdate(client: TelegramBotApiClient, update: JsonObject, log: (String, String) -> Unit)

    /** Called periodically (default once a minute) for scheduled work such as queue flushes. */
    suspend fun onTick(client: TelegramBotApiClient, log: (String, String) -> Unit) {}

    /**
     * Heartbeat nudge after the CPU may have slept: coroutine `delay()` runs on the monotonic clock,
     * which pauses in deep sleep, so scheduled work can be late. Default: run the regular tick now.
     */
    suspend fun onHeartbeat(client: TelegramBotApiClient, log: (String, String) -> Unit, nowMs: Long) {
        onTick(client, log)
    }

    fun tickIntervalMs(): Long = 60_000L

    fun workspace(): File? = null
}
