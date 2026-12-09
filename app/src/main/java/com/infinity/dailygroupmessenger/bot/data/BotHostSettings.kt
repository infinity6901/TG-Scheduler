package com.infinity.dailygroupmessenger.bot.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** How often the Doze keep-alive alarm fires while bots are running. */
@Serializable
enum class HeartbeatMode(val minutes: Int, val label: String) {
    OFF(0, "Off"),
    MIN_5(5, "5m"),
    MIN_10(10, "10m"),
    MIN_15(15, "15m");

    /** Interval in ms, or null when the heartbeat is disabled. */
    val intervalMs: Long? get() = if (minutes <= 0) null else minutes * 60_000L

    /** When the next alarm should fire if scheduled at [baseMs]; null when [OFF]. */
    fun triggerAt(baseMs: Long): Long? = intervalMs?.let { baseMs + it }
}

/** When BotHostService holds a CPU `PARTIAL_WAKE_LOCK`. */
@Serializable
enum class WakeLockMode(val label: String) {
    OFF("Off"),
    CHARGING_ONLY("Charging"),
    ALWAYS("Always")
}

@Serializable
data class BotHostSettings(
    val heartbeat: HeartbeatMode = HeartbeatMode.MIN_5,
    val wakeLock: WakeLockMode = WakeLockMode.OFF
)

/**
 * Persists [BotHostSettings] in `filesDir/bot_host_settings.json`. Kept apart from `bots_config.json`
 * (a bare list of bots) so the existing config format is untouched. Process-wide singleton so the
 * UI, BotHostService and the heartbeat receiver always see the same values.
 */
class BotHostSettingsStore internal constructor(private val file: File) {

    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true; encodeDefaults = true }
    private val _settings = MutableStateFlow(read())
    val settings: StateFlow<BotHostSettings> = _settings.asStateFlow()

    @Synchronized
    fun update(transform: (BotHostSettings) -> BotHostSettings) {
        val next = transform(_settings.value)
        if (next == _settings.value) return
        file.parentFile?.mkdirs()
        file.writeText(json.encodeToString(BotHostSettings.serializer(), next))
        _settings.value = next
    }

    private fun read(): BotHostSettings = runCatching {
        if (file.exists()) json.decodeFromString(BotHostSettings.serializer(), file.readText())
        else BotHostSettings()
    }.getOrDefault(BotHostSettings())

    companion object {
        const val FILE_NAME = "bot_host_settings.json"

        @Volatile
        private var instance: BotHostSettingsStore? = null

        fun get(context: Context): BotHostSettingsStore =
            instance ?: synchronized(this) {
                instance ?: BotHostSettingsStore(File(context.applicationContext.filesDir, FILE_NAME))
                    .also { instance = it }
            }

        /** Test factory (no Android Context). */
        internal fun forFile(file: File) = BotHostSettingsStore(file)
    }
}
