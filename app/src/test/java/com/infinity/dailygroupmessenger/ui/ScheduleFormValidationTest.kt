package com.infinity.dailygroupmessenger.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduleFormValidationTest {
    @Test
    fun blankAndOrderedDelaysAreValid() {
        assertTrue(ScheduleFormValidation.delaysValid("", ""))
        assertTrue(ScheduleFormValidation.delaysValid("3", ""))
        assertTrue(ScheduleFormValidation.delaysValid("3", "8"))
        assertTrue(ScheduleFormValidation.delaysValid("5", "5"))
    }

    @Test
    fun minAboveMaxIsInvalid() {
        assertFalse(ScheduleFormValidation.delaysValid("9", "2"))
    }

    @Test
    fun nonNumbersAreInvalid() {
        assertFalse(ScheduleFormValidation.delaysValid("a", "2"))
        assertFalse(ScheduleFormValidation.delaysValid("1", "99999999999"))
    }
}
