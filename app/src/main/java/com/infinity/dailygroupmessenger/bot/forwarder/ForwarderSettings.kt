package com.infinity.dailygroupmessenger.bot.forwarder

/**
 * Settings of a running forwarder that an admin can change from chat (`/fwd set key value`). Changes are kept as
 * text overrides on top of the bot's saved configuration, so `reset` simply drops the override.
 */
object ForwarderSettings {

    val KEYS: List<String> = listOf(
        "media_only", "photos_only", "documents_only", "skip_forwards", "skip_links", "skip_buttons", "drop_author", "backfill_all", "dry_run",
        "max_caption_len", "forward_delay", "backfill_delay", "joins_delay",
        "require_tags", "file_exts", "skip_words", "allow_links", "sources", "target", "extra_targets", "joins_channel"
    )

    /**
     * These need the forwarder to reconnect before they take effect. Everything else (including the joins_*
     * keys, which are read through the effective config on each use) applies immediately.
     */
    val RESTART_KEYS: Set<String> = setOf("sources", "target", "extra_targets")

    private val BOOLS = setOf("media_only", "photos_only", "documents_only", "skip_forwards", "skip_links", "skip_buttons", "drop_author", "backfill_all", "dry_run")
    private val INT_MIN = mapOf(
        "max_caption_len" to 0, "forward_delay" to 0, "backfill_delay" to 0, "joins_delay" to 1
    )
    private val INT_MAX = mapOf(
        "max_caption_len" to 100_000, "forward_delay" to 3_600, "backfill_delay" to 3_600, "joins_delay" to 3_600
    )
    private val LISTS =setOf("require_tags", "file_exts", "skip_words", "allow_links", "sources", "extra_targets")
    private val LOWERCASE_LISTS = setOf("require_tags", "file_exts", "skip_words", "allow_links")

    sealed class Parsed {
        /** [value] is the canonical text stored as the override. */
        data class Ok(val value: String) : Parsed()
        data class Error(val message: String) : Parsed()
    }

    fun normalizeKey(raw: String): String = raw.trim().lowercase().replace('-', '_')

    /** Turns what an admin typed into the canonical text of the new value, given the current configuration. */
    fun parse(key: String, raw: String, current: ForwarderConfig): Parsed {
        val text = raw.trim()
        return when (key) {
            in BOOLS -> parseBool(text)
            in INT_MIN -> parseNumber(text, INT_MIN.getValue(key), INT_MAX.getValue(key))
            in LISTS -> parseList(key, text, current)
            "target", "joins_channel" ->
                if (text.isEmpty()) Parsed.Error("give a value") else Parsed.Ok(text)
            else -> Parsed.Error("unknown setting")
        }
    }

    private fun parseBool(text: String): Parsed = when (text.lowercase()) {
        "1", "true", "yes", "on", "y" -> Parsed.Ok("on")
        "0", "false", "no", "off", "n" -> Parsed.Ok("off")
        else -> Parsed.Error("use on or off")
    }

    private fun parseNumber(text: String, min: Int, max: Int): Parsed {
        val n = text.toDoubleOrNull()?.takeIf { it.isFinite() }
            ?: return Parsed.Error("use a number of seconds or characters")
        if (n > max) return Parsed.Error("must be at most $max")
        val whole = kotlin.math.ceil(n).toInt()
        return if (whole < min) Parsed.Error("must be at least $min") else Parsed.Ok(whole.toString())
    }

    private fun isListOp(token: String): Boolean =
        token.length > 1 && (token[0] == '+' || (token[0] == '-' && !Regex("-\\d+").matches(token)))

    private fun parseList(key: String, text: String, current: ForwarderConfig): Parsed {
        val tokens = text.split(Regex("[,;\\s]+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return Parsed.Error("give a value, or 'none' to clear")
        val lower = key in LOWERCASE_LISTS
        fun norm(s: String) = if (lower) s.lowercase() else s
        val result: List<String> = when {
            tokens.size == 1 && tokens[0].equals("none", true) -> emptyList()
            tokens.all(::isListOp) -> {
                var list = listValue(current, key)
                for (t in tokens) {
                    val v = norm(t.substring(1))
                    list = if (t[0] == '+') {
                        if (list.any { it.equals(v, true) }) list else list + v
                    } else {
                        list.filterNot { it.equals(v, true) }
                    }
                }
                list
            }
            else -> tokens.map(::norm)
        }
        if (key == "sources" && result.isEmpty()) return Parsed.Error("at least one source is needed")
        return Parsed.Ok(result.joinToString(","))
    }

    private fun listValue(cfg: ForwarderConfig, key: String): List<String> = when (key) {
        "require_tags" -> cfg.requireTags
        "file_exts" -> cfg.fileExtensions
        "skip_words" -> cfg.skipWords
        "allow_links" -> cfg.allowLinks
        "sources" -> cfg.sources
        "extra_targets" -> cfg.extraTargets
        else -> emptyList()
    }

    private fun toList(canonical: String): List<String> = canonical.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    /** The configuration with one canonical override applied. */
    fun apply(cfg: ForwarderConfig, key: String, value: String): ForwarderConfig = when (key) {
        "media_only" -> cfg.copy(mediaOnly = value == "on")
        "photos_only" -> cfg.copy(photosOnly = value == "on")
        "documents_only" -> cfg.copy(documentsOnly = value == "on")
        "skip_forwards" -> cfg.copy(skipForwards = value == "on")
        "skip_links" -> cfg.copy(skipLinks = value == "on")
        "skip_buttons" -> cfg.copy(skipButtons = value == "on")
        "drop_author" -> cfg.copy(dropAuthor = value == "on")
        "backfill_all" -> cfg.copy(backfillAllOnStart = value == "on")
        "dry_run" -> cfg.copy(dryRun = value == "on")
        "max_caption_len" -> cfg.copy(maxCaptionLen = value.toIntOrNull() ?: cfg.maxCaptionLen)
        "forward_delay" -> cfg.copy(forwardDelaySec = value.toIntOrNull() ?: cfg.forwardDelaySec)
        "backfill_delay" -> cfg.copy(backfillDelaySec = value.toIntOrNull() ?: cfg.backfillDelaySec)
        "joins_delay" -> cfg.copy(joinsDelaySec = value.toIntOrNull() ?: cfg.joinsDelaySec)
        "require_tags" -> cfg.copy(requireTags = toList(value))
        "file_exts" -> cfg.copy(fileExtensions = toList(value))
        "skip_words" -> cfg.copy(skipWords = toList(value))
        "allow_links" -> cfg.copy(allowLinks = toList(value))
        "sources" -> toList(value).takeIf { it.isNotEmpty() }?.let { cfg.copy(sources = it) } ?: cfg
        "extra_targets" -> cfg.copy(extraTargets = toList(value))
        "target" -> cfg.copy(target = value)
        "joins_channel" -> cfg.copy(joinsChannel = value)
        else -> cfg
    }

    fun effective(base: ForwarderConfig, overrides: Map<String, String>): ForwarderConfig =
        overrides.entries.fold(base) { cfg, (k, v) -> if (k in KEYS) apply(cfg, k, v) else cfg }

    /** The current value of a setting as text for display. */
    fun display(cfg: ForwarderConfig, key: String): String = when (key) {
        "media_only" -> onOff(cfg.mediaOnly)
        "photos_only" -> onOff(cfg.photosOnly)
        "documents_only" -> onOff(cfg.documentsOnly)
        "skip_forwards" -> onOff(cfg.skipForwards)
        "skip_links" -> onOff(cfg.skipLinks)
        "skip_buttons" -> onOff(cfg.skipButtons)
        "drop_author" -> onOff(cfg.dropAuthor)
        "backfill_all" -> onOff(cfg.backfillAllOnStart)
        "dry_run" -> onOff(cfg.dryRun)
        "max_caption_len" -> cfg.maxCaptionLen.toString()
        "forward_delay" -> cfg.forwardDelaySec.toString()
        "backfill_delay" -> cfg.backfillDelaySec.toString()
        "joins_delay" -> cfg.joinsDelaySec.toString()
        "require_tags" -> listText(cfg.requireTags)
        "file_exts" -> listText(cfg.fileExtensions)
        "skip_words" -> listText(cfg.skipWords)
        "allow_links" -> listText(cfg.allowLinks)
        "sources" -> listText(cfg.sources)
        "extra_targets" -> listText(cfg.extraTargets)
        "target" -> cfg.target.ifBlank { "(none)" }
        "joins_channel" -> cfg.joinsChannel.ifBlank { "(none)" }
        else -> ""
    }

    private fun onOff(b: Boolean) = if (b) "on" else "off"
    private fun listText(l: List<String>) = l.joinToString(", ").ifEmpty { "(none)" }
}
