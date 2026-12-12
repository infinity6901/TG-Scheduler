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
    val skipForwards: Boolean = false,
    val skipLinks: Boolean = false,
    val skipButtons: Boolean = false,
    val skipWords: List<String> = emptyList(),
    /** Send a copy without the "Forwarded from" header. */
    val dropAuthor: Boolean = true,
    /** Pause between forwarded posts, seconds. */
    val forwardDelaySec: Int = 2,
    /** On every start, also forward the latest N posts of each source (already handled ones are skipped). */
    val backfillOnStart: Int = 0,
    /** Log what would be forwarded without forwarding anything. */
    val dryRun: Boolean = false
)

/** What the filter needs to know about a post; keeps the rules independent of TDLib classes. */
data class FwdMessageInfo(
    /** photo, video, document, text or other. */
    val kind: String,
    val text: String,
    val hasLink: Boolean,
    val hasButtons: Boolean,
    val isForward: Boolean
)

object ForwardFilter {

    /** Returns why a post must be skipped, or null when it should be forwarded. */
    fun skipReason(info: FwdMessageInfo, cfg: ForwarderConfig): String? {
        val isMedia = info.kind == "photo" || info.kind == "video" || info.kind == "document"
        val reason: String? = when {
            cfg.photosOnly && info.kind != "photo" -> "not a photo"
            cfg.mediaOnly && !isMedia -> "not media"
            cfg.skipForwards && info.isForward -> "forwarded post"
            cfg.skipLinks && info.hasLink -> "contains a link"
            cfg.skipButtons && info.hasButtons -> "has buttons"
            else -> null
        }
        if (reason != null) return reason
        val haystack = info.text.lowercase()
        val hit = cfg.skipWords.map { it.trim() }.filter { it.isNotEmpty() }
            .firstOrNull { haystack.contains(it.lowercase()) }
        return if (hit != null) "skip word \"$hit\"" else null
    }

    /** A grouped album is judged by its media kind of the first item and the combined captions. */
    fun combine(items: List<FwdMessageInfo>): FwdMessageInfo = FwdMessageInfo(
        kind = items.firstOrNull()?.kind ?: "other",
        text = items.joinToString("\n") { it.text }.trim(),
        hasLink = items.any { it.hasLink },
        hasButtons = items.any { it.hasButtons },
        isForward = items.any { it.isForward }
    )
}

/** Progress that survives restarts: newest message seen per source and which ids were already handled. */
@Serializable
data class ForwarderState(
    val lastSeen: Map<String, Long> = emptyMap(),
    val handled: Map<String, List<Long>> = emptyMap(),
    /** Posts whose forward failed for a transient reason; retried later instead of being skipped for good. */
    val failed: Map<String, List<Long>> = emptyMap()
) {
    fun isHandled(chatId: Long, messageId: Long): Boolean =
        handled[chatId.toString()]?.contains(messageId) == true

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
