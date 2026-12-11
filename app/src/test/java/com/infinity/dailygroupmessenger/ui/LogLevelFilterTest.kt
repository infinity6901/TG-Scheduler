package com.infinity.dailygroupmessenger.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class LogLevelFilterTest {
    private val levels = listOf("INFO", "STDOUT", "WARN", "ERROR", "STDERR")

    private fun shown(filter: LogLevelFilter) = levels.filter(filter::matches)

    @Test
    fun allShowsEverything() = assertEquals(levels, shown(LogLevelFilter.ALL))

    @Test
    fun warningsIncludeErrors() =
        assertEquals(listOf("WARN", "ERROR", "STDERR"), shown(LogLevelFilter.WARN))

    @Test
    fun errorsOnly() = assertEquals(listOf("ERROR", "STDERR"), shown(LogLevelFilter.ERROR))
}
