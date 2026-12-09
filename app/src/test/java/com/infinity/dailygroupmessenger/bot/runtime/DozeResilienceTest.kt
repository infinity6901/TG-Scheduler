package com.infinity.dailygroupmessenger.bot.runtime

import com.infinity.dailygroupmessenger.bot.data.BotHostSettings
import com.infinity.dailygroupmessenger.bot.data.BotHostSettingsStore
import com.infinity.dailygroupmessenger.bot.data.HeartbeatMode
import com.infinity.dailygroupmessenger.bot.data.WakeLockMode
import com.infinity.dailygroupmessenger.bot.nativeengine.NativeBotRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class DozeResilienceTest {

    // ---- heartbeat interval / next-run ------------------------------------------------------

    @Test
    fun heartbeatIntervalsMatchTheOptions() {
        assertNull(HeartbeatMode.OFF.intervalMs)
        assertEquals(5 * 60_000L, HeartbeatMode.MIN_5.intervalMs)
        assertEquals(10 * 60_000L, HeartbeatMode.MIN_10.intervalMs)
        assertEquals(15 * 60_000L, HeartbeatMode.MIN_15.intervalMs)
    }

    @Test
    fun nextTriggerIsBasePlusInterval() {
        assertEquals(1_000L + 300_000L, HeartbeatMode.MIN_5.triggerAt(1_000L))
        assertEquals(1_000L + 900_000L, HeartbeatMode.MIN_15.triggerAt(1_000L))
        assertNull(HeartbeatMode.OFF.triggerAt(1_000L))
    }

    @Test
    fun defaultsAreFiveMinuteHeartbeatAndNoWakeLock() {
        val d = BotHostSettings()
        assertEquals(HeartbeatMode.MIN_5, d.heartbeat)
        assertEquals(WakeLockMode.OFF, d.wakeLock)
    }

    @Test
    fun settingsPersistAndReloadFromDisk() {
        val file = Files.createTempDirectory("hostsettings").toFile().resolve("bot_host_settings.json")
        val store = BotHostSettingsStore.forFile(file)
        assertEquals(BotHostSettings(), store.settings.value)
        store.update { it.copy(heartbeat = HeartbeatMode.MIN_15, wakeLock = WakeLockMode.CHARGING_ONLY) }

        val reloaded = BotHostSettingsStore.forFile(file)
        assertEquals(HeartbeatMode.MIN_15, reloaded.settings.value.heartbeat)
        assertEquals(WakeLockMode.CHARGING_ONLY, reloaded.settings.value.wakeLock)
        file.parentFile.deleteRecursively()
    }

    @Test
    fun corruptSettingsFallBackToDefaults() {
        val file = Files.createTempDirectory("hostsettings").toFile().resolve("bot_host_settings.json")
        file.writeText("{nope")
        assertEquals(BotHostSettings(), BotHostSettingsStore.forFile(file).settings.value)
        file.parentFile.deleteRecursively()
    }

    // ---- wake-lock mode state transitions ---------------------------------------------------

    @Test
    fun offModeNeverHoldsTheLock() {
        listOf(true, false).forEach { charging ->
            assertFalse(WakeLockPolicy.shouldHold(WakeLockMode.OFF, charging, runningBots = 3))
        }
    }

    @Test
    fun chargingOnlyFollowsPowerState() {
        assertFalse(WakeLockPolicy.shouldHold(WakeLockMode.CHARGING_ONLY, charging = false, runningBots = 1))
        assertTrue(WakeLockPolicy.shouldHold(WakeLockMode.CHARGING_ONLY, charging = true, runningBots = 1))
        // unplugged again -> released
        assertFalse(WakeLockPolicy.shouldHold(WakeLockMode.CHARGING_ONLY, charging = false, runningBots = 1))
    }

    @Test
    fun alwaysHoldsWhileAnyBotRuns() {
        assertTrue(WakeLockPolicy.shouldHold(WakeLockMode.ALWAYS, charging = false, runningBots = 1))
        assertTrue(WakeLockPolicy.shouldHold(WakeLockMode.ALWAYS, charging = true, runningBots = 2))
    }

    @Test
    fun noBotsMeansNoLockInAnyMode() {
        WakeLockMode.values().forEach { mode ->
            listOf(true, false).forEach { charging ->
                assertFalse("$mode charging=$charging", WakeLockPolicy.shouldHold(mode, charging, runningBots = 0))
            }
        }
    }

    @Test
    fun pluggedExtraMapping() {
        assertFalse(WakeLockPolicy.isPlugged(0))
        assertTrue(WakeLockPolicy.isPlugged(1)) // AC
        assertTrue(WakeLockPolicy.isPlugged(2)) // USB
        assertTrue(WakeLockPolicy.isPlugged(4)) // wireless
    }

    // ---- stalled poll detection -------------------------------------------------------------

    @Test
    fun pollIsStalledOnlyPastTheThreshold() {
        val t = NativeBotRunner.STALL_THRESHOLD_MS
        assertFalse(NativeBotRunner.isPollStalled(nowMs = 100_000L, lastPollMs = 100_000L - t, thresholdMs = t))
        assertTrue(NativeBotRunner.isPollStalled(nowMs = 100_001L, lastPollMs = 100_000L - t, thresholdMs = t))
        assertEquals(60_000L, t)
    }
}
