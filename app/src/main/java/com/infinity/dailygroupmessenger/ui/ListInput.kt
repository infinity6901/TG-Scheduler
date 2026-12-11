package com.infinity.dailygroupmessenger.ui

/**
 * Splits text typed into a multi-value field. Commas, semicolons and new lines always separate
 * entries; whitespace does too when [splitOnSpaces] is set (for chat IDs and @usernames, which never
 * contain spaces). Blank entries are dropped.
 */
internal fun parseList(raw: String, splitOnSpaces: Boolean = false): List<String> {
    val separators = if (splitOnSpaces) charArrayOf(',', ';', '\n', '\r', ' ', '\t') else charArrayOf(',', ';', '\n', '\r')
    return raw.split(*separators).map(String::trim).filter(String::isNotEmpty)
}
