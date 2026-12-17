package com.infinity.dailygroupmessenger.bot.nativeengine.modules

import com.infinity.dailygroupmessenger.bot.nativeengine.array
import com.infinity.dailygroupmessenger.bot.nativeengine.number
import com.infinity.dailygroupmessenger.bot.nativeengine.obj
import com.infinity.dailygroupmessenger.bot.nativeengine.text
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** One media file of a queued post, referenced by Telegram `file_id` (no bytes are stored). */
@Serializable
data class MediaRef(
    val type: String,
    val fileId: String,
    val fileUniqueId: String = ""
)

private val HASHTAG_RE = Regex("#[^\\s#@.,;:!?()\\[\\]{}<>\"']+")

/** Quiet window in minutes since midnight: [start, end). Wraps over midnight when start > end. */
data class QuietWindow(val startMin: Int, val endMin: Int) {
    fun contains(minuteOfDay: Int): Boolean =
        if (startMin < endMin) minuteOfDay in startMin until endMin
        else minuteOfDay >= startMin || minuteOfDay < endMin
}

object QueuePosterSupport {

    const val CAPTION_TAGS = "tags"
    const val CAPTION_FULL = "full"
    const val CAPTION_NONE = "none"
    const val MAX_CAPTION = 1024

    /** Parses `23:30-07:00` (or `23.30-07.00`). Returns null when invalid, empty or zero-length. */
    fun parseQuietHours(raw: String): QuietWindow? {
        val s = raw.trim()
        if (s.isEmpty() || !s.contains('-')) return null
        val re = Regex("(\\d{1,2})[:.](\\d{2})")
        val a = re.matchEntire(s.substringBefore('-').trim()) ?: return null
        val b = re.matchEntire(s.substringAfter('-').trim()) ?: return null
        val sh = a.groupValues[1].toInt()
        val sm = a.groupValues[2].toInt()
        val eh = b.groupValues[1].toInt()
        val em = b.groupValues[2].toInt()
        // Hours 0..23 and minutes 0..59: "10:99" must be rejected, not normalised to 11:39.
        if (sh > 23 || eh > 23 || sm > 59 || em > 59) return null
        val start = sh * 60 + sm
        val end = eh * 60 + em
        if (start == end) return null
        return QuietWindow(start, end)
    }

    fun extractHashtags(text: String?): List<String> {
        val seen = HashSet<String>()
        val out = ArrayList<String>()
        for (m in HASHTAG_RE.findAll(text.orEmpty())) {
            if (seen.add(m.value.lowercase())) out.add(m.value)
        }
        return out
    }

    /** Builds the posted caption: only hashtags (default), the full caption, or nothing, plus extra tags. */
    fun buildCaption(rawCaption: String, tags: List<String>, mode: String, extraHashtags: String): String {
        val extra = extraHashtags.split(Regex("\\s+")).filter { it.isNotBlank() }
            .map { if (it.startsWith("#")) it else "#$it" }
        val parts: List<String>
        when (mode) {
            CAPTION_NONE -> parts = extra
            CAPTION_FULL -> {
                val base = rawCaption.trim()
                val have = extractHashtags(base).map { it.lowercase() }.toSet()
                val add = extra.filter { it.lowercase() !in have }
                val text = if (base.isNotEmpty() && add.isNotEmpty()) base + "\n" + add.joinToString(" ")
                else if (base.isNotEmpty()) base else add.joinToString(" ")
                return text.take(MAX_CAPTION)
            }
            else -> parts = tags + extra
        }
        val seen = HashSet<String>()
        val unique = parts.filter { seen.add(it.lowercase()) }
        return unique.joinToString(" ").take(MAX_CAPTION)
    }

    /**
     * Splits an item into sendable groups of at most 10. Telegram will not mix documents with
     * photos/videos in one album, so photos/videos go first and documents follow as their own album.
     */
    fun planSends(media: List<MediaRef>): List<List<MediaRef>> {
        val visual = media.filter { it.type == "photo" || it.type == "video" }
        val docs = media.filter { it.type == "document" }
        val groups = ArrayList<MutableList<MediaRef>>()
        for (pool in listOf(visual, docs)) {
            var start = 0
            while (start < pool.size) {
                val chunk = pool.subList(start, minOf(start + 10, pool.size)).toMutableList()
                val last = groups.lastOrNull()
                if (chunk.size == 1 && last != null && last.size < 10 && last[0].type == chunk[0].type) {
                    last.add(chunk[0])
                } else {
                    groups.add(chunk)
                }
                start += 10
            }
        }
        return groups
    }

    /** Extracts the photo / video / document of a Telegram message, or null for anything else. */
    fun extractMedia(message: JsonObject): MediaRef? {
        val photos = message.array("photo")
        if (photos.isNotEmpty()) {
            val best = photos.last()
            val id = best.text("file_id") ?: return null
            return MediaRef("photo", id, best.text("file_unique_id").orEmpty())
        }
        for (kind in listOf("video", "document")) {
            val o = message.obj(kind) ?: continue
            val id = o.text("file_id") ?: continue
            return MediaRef(kind, id, o.text("file_unique_id").orEmpty())
        }
        return null
    }

    /** `orig:<chat>:<message>` when forwarded from a channel, so re-forwarding the same post is deduped. */
    fun extractOriginKey(message: JsonObject): String {
        val origin = message.obj("forward_origin")
        if (origin != null && origin.text("type") == "channel") {
            val chat = origin.obj("chat")?.number("id")
            val mid = origin.number("message_id")
            if (chat != null && mid != null) return "orig:$chat:$mid"
        }
        val fchat = message.obj("forward_from_chat")?.number("id")
        val fmid = message.number("forward_from_message_id")
        if (fchat != null && fmid != null) return "orig:$fchat:$fmid"
        return ""
    }

    /** `@name`, `t.me/name`, `https://t.me/name` or a numeric id -> value for the Bot API chat_id. */
    fun parseChannelRef(raw: String): String? {
        var r = raw.trim()
        r = r.replace(Regex("^(https?://)?(t|telegram)\\.me/", RegexOption.IGNORE_CASE), "").trim('/', ' ')
        if (Regex("-?\\d{5,}").matches(r)) return r
        r = r.trimStart('@')
        if (Regex("[A-Za-z][A-Za-z0-9_]{3,}").matches(r)) return "@$r"
        return null
    }

    fun dedupeKeys(media: List<MediaRef>, mediaGroupId: String?, originKeys: List<String>): List<String> {
        val keys = LinkedHashSet<String>()
        if (!mediaGroupId.isNullOrBlank()) keys.add("mg:$mediaGroupId")
        originKeys.filter { it.isNotBlank() }.forEach { keys.add(it) }
        media.forEach { if (it.fileUniqueId.isNotBlank()) keys.add("fuid:${it.fileUniqueId}") }
        return keys.toList()
    }
}
