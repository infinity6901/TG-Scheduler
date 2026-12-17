package com.infinity.dailygroupmessenger.bot.forwarder

import kotlinx.serialization.Serializable

/** Settings of one "Channel Forwarder" bot (stored inside `BotConfig.moduleConfigJson`). */
@Serializable
data class ForwarderConfig(
    /** Id of the logged-in account (Schedule tab -> Accounts) the forwarder runs as. */
    val accountId: String = "",
    /** Source channels the account has joined: `@name`, `t.me/name` or a numeric chat id. */
    val sources: List<String> = emptyList(),
    /** Where posts go: `@botusername` (e.g. the queue poster bot), another chat, or a numeric id. */
    val target: String = "",
    /** More targets that get every forwarded post in addition to [target]. */
    val extraTargets: List<String> = emptyList(),
    val mediaOnly: Boolean = true,
    val photosOnly: Boolean = false,
    /** Only forward file/document attachments (skips compressed photos, videos, text, etc.). */
    val documentsOnly: Boolean = false,
    /** Only forward posts whose caption/text contains at least one of these tags/words (case-insensitive); empty = any. */
    val requireTags: List<String> = emptyList(),
    /** Only forward documents whose filename ends with one of these extensions (e.g. `pdf`, `.zip`); empty = any. */
    val fileExtensions: List<String> = emptyList(),
    val skipForwards: Boolean = false,
    val skipLinks: Boolean = false,
    val skipButtons: Boolean = false,
    val skipWords: List<String> = emptyList(),
    /** Skip posts whose caption is longer than this many characters; 0 = no limit. */
    val maxCaptionLen: Int = 0,
    /** Domains, `@handles` or paths (e.g. `pixiv.net`, `t.me/mychannel`) that are never treated as promo links. */
    val allowLinks: List<String> = emptyList(),
    /** Send a copy without the "Forwarded from" header. */
    val dropAuthor: Boolean = true,
    /** Pause between live forwarded posts, seconds. */
    val forwardDelaySec: Int = 2,
    /** Pause between forwards while catching up on past posts; kept longer so big histories stay flood-safe. */
    val backfillDelaySec: Int = 4,
    /** On every start, also forward the latest N posts of each source (already handled ones are skipped). */
    val backfillOnStart: Int = 0,
    /** On start, queue a full-history backfill of every source (already handled posts are skipped). */
    val backfillAllOnStart: Boolean = false,
    /** Log what would be forwarded without forwarding anything. */
    val dryRun: Boolean = false,
    /** Channel whose pending join requests can be approved from the forwarder tools; the account must be an admin there. */
    val joinsChannel: String = "",
    /** Pause between approvals, seconds; slow on purpose so a big backlog does not look like a raid. */
    val joinsDelaySec: Int = 2
)

/** What the filter needs to know about a post; keeps the rules independent of TDLib classes. */
data class FwdMessageInfo(
    val hasMedia: Boolean,
    /** A photo, or a document whose type is an image. */
    val isPhoto: Boolean,
    val text: String,
    /** Every URL, `@mention` and hidden text-link target found in the text. */
    val links: List<String> = emptyList(),
    /** Targets of inline URL buttons. */
    val buttonUrls: List<String> = emptyList(),
    val buttonLabels: List<String> = emptyList(),
    val isForward: Boolean = false,
    val isDocument: Boolean = false,
    /** Document filenames attached to this message (or album). */
    val fileNames: List<String> = emptyList()
)

/** The source channel a post came from, so links back to it are never treated as promotion. */
data class FwdSource(val username: String = "", val chatId: Long = 0L)

object ForwardFilter {

    /** Returns why a post must be skipped, or null when it should be forwarded. */
    fun skipReason(info: FwdMessageInfo, cfg: ForwarderConfig, source: FwdSource = FwdSource()): String? {
        val simple: String? = when {
            cfg.documentsOnly && !info.isDocument -> "not a document"
            cfg.photosOnly && !info.isPhoto -> "not a photo"
            cfg.mediaOnly && !info.hasMedia -> "not media"
            cfg.skipForwards && info.isForward -> "forwarded post"
            cfg.maxCaptionLen > 0 && info.text.length > cfg.maxCaptionLen ->
                "caption too long (${info.text.length}>${cfg.maxCaptionLen})"
            else -> null
        }
        return simple
            ?: fileExtensionReason(info, cfg)
            ?: requireTagReason(info, cfg)
            ?: skipWordReason(info, cfg)
            ?: linkReason(info, cfg, source)
    }

    private fun fileExtensionReason(info: FwdMessageInfo, cfg: ForwarderConfig): String? {
        val exts = cfg.fileExtensions.map { it.trim().lowercase().trimStart('.') }
            .filter { it.isNotEmpty() }
            .map { ".$it" }
        if (exts.isEmpty()) return null
        val matched = info.fileNames.any { name ->
            val low = name.trim().lowercase()
            exts.any { low.endsWith(it) }
        }
        return if (matched) null else "file extension mismatch"
    }

    private fun requireTagReason(info: FwdMessageInfo, cfg: ForwarderConfig): String? {
        val tags = cfg.requireTags.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        if (tags.isEmpty()) return null
        val low = info.text.lowercase()
        return if (tags.any { low.contains(it) }) null else "missing required tag"
    }

    private fun skipWordReason(info: FwdMessageInfo, cfg: ForwarderConfig): String? {
        val haystack = (info.text + " " + info.buttonLabels.joinToString(" ")).lowercase()
        val hit = cfg.skipWords.map { it.trim() }.filter { it.isNotEmpty() }
            .firstOrNull { haystack.contains(it.lowercase()) }
        return if (hit != null) "skip word \"$hit\"" else null
    }

    private fun linkReason(info: FwdMessageInfo, cfg: ForwarderConfig, source: FwdSource): String? {
        if (cfg.skipButtons) {
            info.buttonUrls.firstOrNull { !isAllowedLink(it, source, cfg.allowLinks) }
                ?.let { return "inline button link (${it.take(40)})" }
        }
        if (cfg.skipLinks) {
            info.links.firstOrNull { !isAllowedLink(it, source, cfg.allowLinks) }
                ?.let { return "external link (${it.take(40)})" }
        }
        return null
    }

    /** A grouped album is judged on all of its messages at once. */
    fun combine(items: List<FwdMessageInfo>): FwdMessageInfo = FwdMessageInfo(
        hasMedia = items.any { it.hasMedia },
        isPhoto = items.any { it.isPhoto },
        text = items.joinToString(" ") { it.text.trim() }.trim(),
        links = items.flatMap { it.links },
        buttonUrls = items.flatMap { it.buttonUrls },
        buttonLabels = items.flatMap { it.buttonLabels },
        isForward = items.any { it.isForward },
        isDocument = items.any { it.isDocument },
        fileNames = items.flatMap { it.fileNames }
    )

    private val URL_RE = Regex("""(?:https?://|t\.me/|telegram\.me/)[^\s<>"']+""", RegexOption.IGNORE_CASE)
    private val MENTION_RE = Regex("""(?<![\w.])@([a-zA-Z0-9_]{4,})""")

    /** URLs and `@mentions` written in the text itself; hidden link targets are added by the caller. */
    fun linksInText(text: String): List<String> =
        URL_RE.findAll(text).map { it.value }.toList() +
            MENTION_RE.findAll(text).map { "@" + it.groupValues[1] }.toList()

    /** `-1001234567890` and `1234567890` both become `1234567890`. */
    fun bareChannelId(chatId: Long): Long =
        if (chatId <= -1_000_000_000_000L) -chatId - 1_000_000_000_000L else kotlin.math.abs(chatId)

    private fun hostOf(urlOrHost: String): String {
        val raw = urlOrHost.trim().lowercase().removePrefix("https://").removePrefix("http://")
        return raw.substringBefore('/').substringBefore('?').substringBefore('#')
            .substringAfter('@').substringBefore(':').trim('.')
    }

    /** True for links to the source channel itself and for anything on the allow list. */
    fun isAllowedLink(urlOrHandle: String, source: FwdSource, allowLinks: List<String>): Boolean {
        val low = urlOrHandle.trim().lowercase()
        if (low.isEmpty() || isSelfLink(low, source)) return true
        val host = if (low.startsWith("@")) "" else hostOf(low)
        return allowLinks.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.any { p ->
            when {
                p.startsWith("@") -> low == p
                "/" in p -> low.contains(p)
                host.isNotEmpty() && (host == p || host.endsWith(".$p")) -> true
                else -> low == "@$p"
            }
        }
    }

    private fun isSelfLink(low: String, source: FwdSource): Boolean {
        val u = source.username.lowercase().removePrefix("@")
        if (u.isNotEmpty()) {
            if (low == "@$u" || low == u) return true
            if ("t.me/$u" in low || "t.me/boost/$u" in low) return true
        }
        val bare = if (source.chatId != 0L) bareChannelId(source.chatId).toString() else ""
        return bare.isNotEmpty() && ("t.me/c/$bare" in low || "t.me/boost?c=$bare" in low)
    }
}

/** Progress that survives restarts: newest message seen per source and which ids were already handled. */
@Serializable
data class ForwarderState(
    val lastSeen: Map<String, Long> = emptyMap(),
    val handled: Map<String, List<Long>> = emptyMap(),
    /** Posts whose forward failed for a transient reason; retried later instead of being skipped for good. */
    val failed: Map<String, List<Long>> = emptyMap(),
    /** Message-id ranges `[lo, hi]` per source that any run (live, last N, date window, full history) already handled. */
    val ranges: Map<String, List<List<Long>>> = emptyMap()
) {
    fun isHandled(chatId: Long, messageId: Long): Boolean =
        handled[chatId.toString()]?.contains(messageId) == true || isCovered(chatId, messageId)

    /** True when a finished run already handled [messageId] of the source. */
    fun isCovered(chatId: Long, messageId: Long): Boolean =
        ranges[chatId.toString()]?.any { it.size == 2 && messageId >= it[0] && messageId <= it[1] } == true

    /** Marks ids [lo]..[hi] of a source as handled; neighbouring and overlapping ranges are merged. */
    fun withCovered(chatId: Long, lo: Long, hi: Long): ForwarderState {
        if (hi < lo || hi <= 0L) return this
        val key = chatId.toString()
        val merged = DoneRanges.merge((ranges[key] ?: emptyList()) + listOf(listOf(maxOf(1L, lo), hi)))
        return copy(ranges = ranges + (key to merged))
    }

    /**
     * Forgets every done range, handled id and pending failure of the given sources. The newest-seen marker
     * ([lastSeen]) is deliberately kept, so the next start still catches up from where it stopped instead of
     * silently skipping posts made while the forwarder was off.
     */
    fun withoutProgress(chatIds: Collection<Long>): ForwarderState {
        val keys = chatIds.map { it.toString() }.toSet()
        return copy(
            ranges = ranges - keys,
            handled = handled - keys,
            failed = failed - keys
        )
    }

    fun markHandled(chatId: Long, messageIds: List<Long>): ForwarderState {
        val key = chatId.toString()
        val merged = ((handled[key] ?: emptyList()) + messageIds).distinct().takeLast(MAX_HANDLED_PER_CHAT)
        val newest = maxOf(lastSeen[key] ?: 0L, messageIds.maxOrNull() ?: 0L)
        val stillFailed = (failed[key] ?: emptyList()).filter { it !in messageIds }
        return copy(
            handled = handled + (key to merged),
            lastSeen = lastSeen + (key to newest),
            failed = if (stillFailed.isEmpty()) failed - key else failed + (key to stillFailed)
        )
    }

    /** Remembers a transient failure; the cursor still moves on, but the ids are retried via [failed]. */
    fun markFailed(chatId: Long, messageIds: List<Long>): ForwarderState {
        val key = chatId.toString()
        val merged = ((failed[key] ?: emptyList()) + messageIds).distinct().takeLast(MAX_FAILED_PER_CHAT)
        return copy(failed = failed + (key to merged)).withLastSeen(chatId, messageIds.maxOrNull() ?: 0L)
    }

    fun withLastSeen(chatId: Long, messageId: Long): ForwarderState {
        val key = chatId.toString()
        return copy(lastSeen = lastSeen + (key to maxOf(lastSeen[key] ?: 0L, messageId)))
    }

    companion object {
        const val MAX_HANDLED_PER_CHAT = 5_000
        const val MAX_FAILED_PER_CHAT = 500
    }
}

/** Splits a list of messages into forwarding units: consecutive messages of one album stay together. */
object ForwardGrouping {
    fun <T> group(items: List<T>, id: (T) -> Long, albumId: (T) -> Long): List<List<T>> {
        val out = ArrayList<MutableList<T>>()
        var currentAlbum = 0L
        for (item in items.sortedBy(id)) {
            val album = albumId(item)
            val last = out.lastOrNull()
            if (album != 0L && last != null && album == currentAlbum) {
                last.add(item)
            } else {
                out.add(mutableListOf(item))
                currentAlbum = album
            }
        }
        return out
    }
}

object DoneRanges {
    /** Sorts ranges and joins those that overlap or touch. */
    fun merge(ranges: List<List<Long>>): List<List<Long>> {
        val out = ArrayList<MutableList<Long>>()
        for (r in ranges.filter { it.size == 2 && it[0] <= it[1] }.sortedBy { it[0] }) {
            val last = out.lastOrNull()
            if (last != null && r[0] <= last[1] + 1) {
                last[1] = maxOf(last[1], r[1])
            } else {
                out.add(mutableListOf(r[0], r[1]))
            }
        }
        return out
    }
}
