package com.infinity.dailygroupmessenger.ui

/** Validation for the delay fields on the Schedule tab. Blank fields fall back to defaults. */
internal object ScheduleFormValidation {
    fun isWholeNumberOrBlank(value: String): Boolean = value.isBlank() || value.toIntOrNull() != null

    /** True when both delays are blank or numbers and the minimum does not exceed the maximum. */
    fun delaysValid(minDelay: String, maxDelay: String): Boolean {
        if (!isWholeNumberOrBlank(minDelay) || !isWholeNumberOrBlank(maxDelay)) return false
        val lo = minDelay.toIntOrNull()
        val hi = maxDelay.toIntOrNull()
        return lo == null || hi == null || lo <= hi
    }
}
