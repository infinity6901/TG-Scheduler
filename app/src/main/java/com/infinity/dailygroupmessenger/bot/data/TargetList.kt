package com.infinity.dailygroupmessenger.bot.data

/** Combines a primary target with extra ones, so a bot can post to several chats. */
object TargetList {
    /** Primary first, then extras; blanks dropped and repeats removed (`@Name` equals `@name`). */
    fun merge(primary: String, extras: List<String>): List<String> {
        val seen = HashSet<String>()
        return (listOf(primary) + extras)
            .map { it.trim() }
            .filter { it.isNotEmpty() && seen.add(it.lowercase()) }
    }
}
