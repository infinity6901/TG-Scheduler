package com.infinity.dailygroupmessenger.ui

/** Level filters offered in the bot log viewer, from most to least verbose. */
internal enum class LogLevelFilter(val label: String) {
    ALL("All"),
    WARN("Warnings+"),
    ERROR("Errors");

    fun matches(level: String): Boolean = when (this) {
        ALL -> true
        WARN -> level in WARN_LEVELS
        ERROR -> level in ERROR_LEVELS
    }

    private companion object {
        val ERROR_LEVELS = setOf("ERROR", "STDERR")
        val WARN_LEVELS = ERROR_LEVELS + "WARN"
    }
}
