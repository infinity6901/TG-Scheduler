package com.infinity.dailygroupmessenger.ui

import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryHintTest {
    @Test
    fun hintsAreMakerSpecificWithGenericFallback() {
        assertTrue(oemBatteryHint("OnePlus").contains("Sleep standby"))
        assertTrue(oemBatteryHint("Xiaomi").contains("Autostart"))
        assertTrue(oemBatteryHint("samsung").contains("Sleeping apps"))
        assertTrue(oemBatteryHint("Pixel").contains("auto-start"))
    }
}
