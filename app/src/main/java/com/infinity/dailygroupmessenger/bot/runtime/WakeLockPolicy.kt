package com.infinity.dailygroupmessenger.bot.runtime

import com.infinity.dailygroupmessenger.bot.data.WakeLockMode

/** Pure decision logic for the optional CPU wake-lock, so state transitions are unit-testable. */
object WakeLockPolicy {

    /** True when BotHostService should hold the wake-lock right now. */
    fun shouldHold(mode: WakeLockMode, charging: Boolean, runningBots: Int): Boolean {
        if (runningBots <= 0) return false
        return when (mode) {
            WakeLockMode.OFF -> false
            WakeLockMode.CHARGING_ONLY -> charging
            WakeLockMode.ALWAYS -> true
        }
    }

    /** `BatteryManager.EXTRA_PLUGGED`: 0 = on battery; AC / USB / wireless / dock are non-zero. */
    fun isPlugged(extraPlugged: Int): Boolean = extraPlugged != 0
}
