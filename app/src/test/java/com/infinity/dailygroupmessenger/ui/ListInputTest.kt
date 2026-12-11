package com.infinity.dailygroupmessenger.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ListInputTest {
    @Test
    fun splitsOnCommasAndNewLines() {
        assertEquals(listOf("@a", "-1001", "@c"), parseList("@a, -1001\n@c"))
    }

    @Test
    fun trailingSeparatorsAndBlanksAreDropped() {
        assertEquals(listOf("@a"), parseList("@a,\n\n , "))
        assertEquals(emptyList<String>(), parseList(""))
    }

    @Test
    fun phrasesKeepSpacesUnlessAskedToSplit() {
        assertEquals(listOf("free money", "spam"), parseList("free money, spam"))
        assertEquals(listOf("@a", "@b"), parseList("@a @b", splitOnSpaces = true))
    }
}
