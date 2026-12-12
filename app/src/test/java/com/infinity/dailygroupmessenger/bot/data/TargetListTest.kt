package com.infinity.dailygroupmessenger.bot.data

import org.junit.Assert.assertEquals
import org.junit.Test

class TargetListTest {
    @Test
    fun primaryComesFirstAndRepeatsAreDropped() {
        assertEquals(
            listOf("@main", "-1002", "@other"),
            TargetList.merge("@main", listOf("-1002", "@MAIN", " @other ", "-1002"))
        )
    }

    @Test
    fun blanksAreIgnored() {
        assertEquals(listOf("-100"), TargetList.merge("", listOf("", "  ", "-100")))
        assertEquals(emptyList<String>(), TargetList.merge("  ", emptyList()))
    }

    @Test
    fun noExtrasKeepsLegacySingleTarget() {
        assertEquals(listOf("@chan"), TargetList.merge("@chan", emptyList()))
    }
}
