package com.infinity.dailygroupmessenger.bot.nativeengine.modules

import com.infinity.dailygroupmessenger.bot.data.TargetList
import com.infinity.dailygroupmessenger.bot.forwarder.ForwarderBridge
import com.infinity.dailygroupmessenger.bot.runtime.BotManager
import com.infinity.dailygroupmessenger.bot.model.QueuePosterConfig
import com.infinity.dailygroupmessenger.bot.nativeengine.NativeBotModule
import com.infinity.dailygroupmessenger.bot.nativeengine.TelegramApiException
import com.infinity.dailygroupmessenger.bot.nativeengine.TelegramBotApiClient
import com.infinity.dailygroupmessenger.bot.nativeengine.bool
import com.infinity.dailygroupmessenger.bot.nativeengine.number
import com.infinity.dailygroupmessenger.bot.nativeengine.obj
import com.infinity.dailygroupmessenger.bot.nativeengine.text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.time.Instant
import java.time.ZoneId
import kotlin.random.Random

/** Settings changed from the admin chat with `/set`; they win over the saved bot config and survive restarts. */
@Serializable
data class QueueOverrides(
    val paused: Boolean = false,
    val intervalMinutes: Int? = null,
    val randomMinMinutes: Int? = null,
    val randomMaxMinutes: Int? = null,
    val postsPerRun: Int? = null,
    val captionMode: String? = null,
    val extraHashtags: String? = null,
    val quietHours: String? = null,
    val channel: String? = null
)

/**
 * Admins send or forward posts to the bot's DM; the bot queues them and posts [postsPerRun] items on a
 * fixed or random schedule, honouring quiet hours. Photos, videos and documents (and whole albums)
 * are queued by file id, deduplicated, and re-sent without a forward header and with a cleaned
 * caption. Any other message is re-sent with `copyMessage`.
 */
class QueuePosterModule(
    private val config: QueuePosterConfig,
    workDir: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: Random = Random.Default,
    /** Reaches a channel forwarder in the same app; looked up only when a /fwd command arrives. */
    private val forwarder: ForwarderBridge = ForwarderBridge { text, poster -> BotManager.runForwarderCommand(text, poster, config.forwarderBotId) }
) : NativeBotModule {

    override val allowedUpdates: List<String> = listOf("message")

    private val dataDir = File(workDir, "data").apply { mkdirs() }
    private val queue = PostQueue(File(dataDir, "queue.json"))
    private val settingsFile = File(dataDir, "queue_settings.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Volatile
    private var overrides: QueueOverrides = loadOverrides()

    @Volatile
    private var nextRunAtMs: Long = clock() + delayMs()

    /** Serializes the regular ticker and heartbeat nudges so a due batch is never flushed twice. */
    private val tickMutex = Mutex()

    private class AlbumBuffer(val fromChatId: String, var lastAddedMs: Long) {
        val media = ArrayList<MediaRef>()
        val messageIds = ArrayList<Long>()
        val origins = ArrayList<String>()
        var caption = ""
    }

    private val albums = LinkedHashMap<String, AlbumBuffer>()
    private val albumLock = Any()

    // ---- effective settings -------------------------------------------------------------------

    val paused: Boolean get() = overrides.paused
    private val postsPerRun: Int get() = (overrides.postsPerRun ?: config.postsPerBatch).coerceIn(1, 100)
    private val captionMode: String get() = overrides.captionMode ?: config.captionMode
    private val extraHashtags: String get() = overrides.extraHashtags ?: config.extraHashtags
    private val targetChatId: String get() = overrides.channel ?: config.targetChatId

    /** Primary channel (or its /set override) plus any extra targets from the bot settings. */
    private val targets: List<String> get() = TargetList.merge(targetChatId, config.extraTargetChatIds)

    private val fixedMinutes: Int
        get() {
            val saved = overrides.intervalMinutes
            val configured = if (config.intervalMinutes > 0) config.intervalMinutes else config.intervalHours * 60
            return (saved ?: configured).coerceIn(1, 1440)
        }

    private val randomMin: Int get() = overrides.randomMinMinutes ?: config.randomMinMinutes
    private val randomMax: Int get() = overrides.randomMaxMinutes ?: config.randomMaxMinutes
    private val randomEnabled: Boolean get() = randomMin > 0 && randomMax >= randomMin

    private fun delayMs(): Long =
        if (randomEnabled) random.nextLong(randomMin * 60_000L, randomMax * 60_000L + 1)
        else fixedMinutes * 60_000L

    private val quietWindow: QuietWindow?
        get() {
            val raw = overrides.quietHours ?: config.quietHours
            if (raw.equals("none", ignoreCase = true)) return null
            if (raw.isNotBlank()) return QueuePosterSupport.parseQuietHours(raw)
            val start = config.quietHoursStart.coerceIn(0, 23)
            val end = config.quietHoursEnd.coerceIn(0, 23)
            return if (start == end) null else QuietWindow(start * 60, end * 60)
        }

    /** Wall-clock time of the next scheduled flush (before quiet hours / pause are considered). */
    val nextPostAtMs: Long get() = nextRunAtMs

    /** True when a scheduled flush is due at [nowMs] by the wall clock (ignores monotonic `delay()` drift). */
    fun isFlushDue(nowMs: Long): Boolean {
        if (paused) return false
        if (nowMs < nextRunAtMs) return false
        return !isQuietAt(nowMs)
    }

    private fun isQuietAt(nowMs: Long): Boolean {
        val window = quietWindow ?: return false
        val t = Instant.ofEpochMilli(nowMs).atZone(ZoneId.systemDefault())
        return window.contains(t.hour * 60 + t.minute)
    }

    internal fun isQuietHour(hour: Int): Boolean = quietWindow?.contains(hour * 60) ?: false

    override fun tickIntervalMs(): Long = 60_000L

    // ---- updates ------------------------------------------------------------------------------

    override suspend fun onUpdate(
        client: TelegramBotApiClient,
        update: JsonObject,
        log: (String, String) -> Unit
    ) {
        val message = update.obj("message") ?: return
        val chatId = message.obj("chat")?.number("id")?.toString() ?: return
        val userId = message.obj("from")?.number("id") ?: 0L
        val isAdmin = config.adminUserIds.contains(userId)
        val text = message.text("text").orEmpty()

        if (text.startsWith("/")) {
            if (!isAdmin) {
                log("WARN", "Ignored admin command from non-admin $userId.")
                return
            }
            handleCommand(client, chatId, text, log)
            return
        }

        if (!isAdmin) {
            log("WARN", "Ignored message from non-admin $userId in queue DM.")
            return
        }

        val messageId = message.number("message_id") ?: return
        val media = QueuePosterSupport.extractMedia(message)
        if (media == null) {
            if (queue.add(QueuedPost(chatId, messageId, message.text("media_group_id")))) {
                log("INFO", "Queued post $messageId (pending=${queue.size()}).")
                runCatching { client.sendMessage(chatId, "Queued. Pending: ${queue.size()}") }
            } else {
                log("ERROR", "Could not queue post $messageId (queue full or not writable).")
                runCatching { client.sendMessage(chatId, "⚠️ Could not queue that: the queue is full (max ${queue.stats().maxPending}) or cannot be saved.") }
            }
            return
        }

        val caption = message.text("caption").orEmpty().trim()
        val origin = QueuePosterSupport.extractOriginKey(message)
        val groupId = message.text("media_group_id")?.trim().orEmpty()
        if (groupId.isNotEmpty()) {
            synchronized(albumLock) {
                val buf = albums.getOrPut(groupId) { AlbumBuffer(chatId, clock()) }
                buf.media.add(media)
                buf.messageIds.add(messageId)
                if (caption.isNotEmpty() && buf.caption.isEmpty()) buf.caption = caption
                if (origin.isNotEmpty()) buf.origins.add(origin)
                buf.lastAddedMs = clock()
            }
            return
        }

        val added = enqueueMedia(chatId, messageId, listOf(media), caption, "", listOf(origin), log)
        val reply = when (added) {
            EnqueueResult.ADDED -> "Queued. Pending: ${queue.size()}"
            EnqueueResult.DUPLICATE -> "Already queued or posted; skipped."
            EnqueueResult.FULL -> "⚠️ The queue is full (max ${queue.stats().maxPending}); nothing was added."
            EnqueueResult.PERSIST_FAILED -> "⚠️ Could not save the queue to disk; nothing was added."
        }
        runCatching { client.sendMessage(chatId, reply) }
    }

    private fun enqueueMedia(
        chatId: String,
        messageId: Long,
        media: List<MediaRef>,
        caption: String,
        groupId: String,
        origins: List<String>,
        log: (String, String) -> Unit
    ): EnqueueResult {
        val keys = QueuePosterSupport.dedupeKeys(media, groupId.ifEmpty { null }, origins)
        val post = QueuedPost(
            fromChatId = chatId,
            messageId = messageId,
            mediaGroupId = groupId.ifEmpty { null },
            media = media,
            caption = caption,
            tags = QueuePosterSupport.extractHashtags(caption),
            keys = keys
        )
        val result = queue.enqueueResult(post)
        when (result) {
            EnqueueResult.ADDED -> log("INFO", "Queued ${media.size} media (pending=${queue.size()}).")
            EnqueueResult.DUPLICATE -> log("INFO", "Skipped duplicate (keys=${keys.size}).")
            EnqueueResult.FULL -> log("ERROR", "Queue is full (max ${queue.stats().maxPending}); dropped ${media.size} media.")
            EnqueueResult.PERSIST_FAILED -> log("ERROR", "Could not save the queue; dropped ${media.size} media.")
        }
        return result
    }

    /** Turns buffered album parts into queue items once no new part arrived for a moment (or when forced). */
    internal fun finalizeAlbums(force: Boolean, log: (String, String) -> Unit) {
        val ready = ArrayList<Pair<String, AlbumBuffer>>()
        val now = clock()
        synchronized(albumLock) {
            val it = albums.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (force || now - e.value.lastAddedMs >= ALBUM_DEBOUNCE_MS) {
                    ready.add(e.key to e.value)
                    it.remove()
                }
            }
        }
        for ((groupId, buf) in ready) {
            enqueueMedia(buf.fromChatId, buf.messageIds.first(), buf.media, buf.caption, groupId, buf.origins, log)
        }
    }

    // ---- scheduling ---------------------------------------------------------------------------

    override suspend fun onTick(client: TelegramBotApiClient, log: (String, String) -> Unit) {
        tickMutex.withLock {
            finalizeAlbums(force = false, log = log)
            val now = clock()
            if (!isFlushDue(now)) return
            finalizeAlbums(force = true, log = log)
            val sent = flush(client, postsPerRun, log)
            if (sent == 0) log("INFO", "Queue empty; waiting for next interval.")
            nextRunAtMs = now + delayMs()
        }
    }

    override suspend fun onHeartbeat(client: TelegramBotApiClient, log: (String, String) -> Unit, nowMs: Long) {
        if (isFlushDue(nowMs)) {
            log("INFO", "Heartbeat: scheduled post was overdue (device slept); flushing now.")
        }
        onTick(client, log)
    }

    // ---- commands -----------------------------------------------------------------------------

    private suspend fun handleCommand(
        client: TelegramBotApiClient,
        chatId: String,
        text: String,
        log: (String, String) -> Unit
    ) {
        val parts = text.trim().split(Regex("\\s+"))
        val command = parts.first().substringBefore('@').lowercase()
        val args = parts.drop(1)
        finalizeAlbums(force = true, log = log)
        val reply: String = when (command) {
            "/start", "/status", "/stats", "/help" -> statusText()
            "/pause" -> { saveOverrides(overrides.copy(paused = true)); "⏸ Scheduled posting <b>paused</b>." }
            "/resume" -> { saveOverrides(overrides.copy(paused = false)); "▶️ Scheduled posting <b>resumed</b>." }
            "/clear" -> "🗑 Cleared <b>${queue.clear()}</b> queued item(s) (posted history preserved)."
            "/retry" -> {
                val n = queue.requeueFailed()
                if (n > 0) "🔁 Put <b>$n</b> failed item(s) back in the queue." else "No failed items."
            }
            "/post", "/flush" -> {
                val want = args.firstOrNull()?.toIntOrNull()?.coerceIn(1, 100) ?: postsPerRun
                val sent = tickMutex.withLock { flush(client, want, log) }
                if (sent > 0) "✅ Posted <b>$sent</b> item(s) to the channel. Pending: ${queue.size()}"
                else "⚠️ Nothing was posted (queue empty, or the channel is not set / rejected the post)."
            }
            "/set" -> handleSet(client, args, log)
            "/fwd", "/backfill" -> forwarderReply(client, text)
            else -> statusText()
        }
        log("INFO", "Admin command $command handled.")
        runCatching { client.sendMessage(chatId, reply) }
    }

    private var ownUsername: String? = null

    private suspend fun forwarderReply(client: TelegramBotApiClient, text: String): String {
        // Only cache a real username: a failed getMe must not stick as "" for the rest of the run.
        val username = ownUsername
            ?: runCatching { client.getMe().username }.getOrNull().orEmpty().also { if (it.isNotEmpty()) ownUsername = it }
        return runCatching { forwarder.run(text, username) }
            .getOrElse { e ->
                if (e is CancellationException) throw e
                "⚠️ The forwarder could not run that: ${esc(e.message.orEmpty())}"
            }
            ?: "No channel forwarder is running in this app. Start one from the Bots tab."
    }

    private fun schedulerText(): String =
        if (randomEnabled) "random ${randomMin}–${randomMax}m" else "every ${fixedMinutes}m"

    private fun statusText(): String {
        val s = queue.stats()
        val remaining = ((nextRunAtMs - clock()) / 1000).coerceAtLeast(0)
        val quiet = quietWindow?.let { "%02d:%02d-%02d:%02d".format(it.startMin / 60, it.startMin % 60, it.endMin / 60, it.endMin % 60) }
            ?: "off"
        val sb = StringBuilder()
        sb.append("📦 <b>Queue Poster</b> · ").append(if (paused) "⏸ PAUSED" else "🟢 RUNNING").append("\n\n")
        sb.append("• Queued: <b>${s.queued}</b> (${s.queuedAlbums} albums, ${s.queuedSingles} singles)\n")
        sb.append("• Posted: <b>${s.posted}</b> · Failed: <b>${s.failed}</b> · Deduped keys: <b>${s.seenKeys}</b>\n")
        sb.append("• Schedule: <b>${schedulerText()}</b> ($postsPerRun/drop) · Next in <b>${remaining / 60}m ${"%02d".format(remaining % 60)}s</b>\n")
        sb.append("• Quiet hours: <b>$quiet</b>\n")
        sb.append("• Channel: <code>${esc(targetChatId.ifBlank { "(not set)" })}</code>\n")
        if (config.extraTargetChatIds.isNotEmpty()) {
            sb.append("• Also posts to: <code>${esc(targets.drop(1).joinToString(", "))}</code>\n")
        }
        sb.append("• Caption: <b>${esc(captionMode)}</b> · Extra tags: <code>${esc(extraHashtags.ifBlank { "(none)" })}</code>\n")
        if (s.failed > 0) sb.append("\n⚠️ ${s.failed} failed item(s): <code>/retry</code> puts them back.\n")
        sb.append("\nCommands: /post [n] · /pause · /resume · /set · /retry · /clear")
        return sb.toString()
    }

    private suspend fun handleSet(
        client: TelegramBotApiClient,
        args: List<String>,
        log: (String, String) -> Unit
    ): String {
        val usage = "Usage: <code>/set interval 60</code> · <code>/set random 30 90</code> · " +
            "<code>/set posts_per_run 1</code> · <code>/set caption_mode tags|full|none</code> · " +
            "<code>/set extra_hashtags #tag</code> · <code>/set quiet_hours 23:30-07:00</code> · " +
            "<code>/set channel @yourchannel</code>"
        if (args.size < 2) return usage
        val key = args[0].lowercase()
        val value = args.drop(1).joinToString(" ").trim()
        val num = args[1].toIntOrNull()
        return when {
            key == "interval" && num != null -> {
                saveOverrides(overrides.copy(intervalMinutes = num.coerceIn(1, 1440), randomMinMinutes = 0, randomMaxMinutes = 0))
                nextRunAtMs = clock() + delayMs()
                "✅ Fixed interval set to <b>${fixedMinutes}m</b>."
            }
            key == "random" && args.size >= 3 && num != null && args[2].toIntOrNull() != null -> {
                val a = num.coerceIn(0, 1440)
                val b = args[2].toInt().coerceIn(0, 1440)
                saveOverrides(overrides.copy(randomMinMinutes = minOf(a, b), randomMaxMinutes = maxOf(a, b)))
                nextRunAtMs = clock() + delayMs()
                "✅ Random interval set to <b>${randomMin}–${randomMax}m</b>."
            }
            (key == "posts_per_run" || key == "count") && num != null -> {
                saveOverrides(overrides.copy(postsPerRun = num.coerceIn(1, 100)))
                "✅ Posts per drop set to <b>$postsPerRun</b>."
            }
            key == "caption_mode" && value.lowercase() in listOf("tags", "full", "none") -> {
                saveOverrides(overrides.copy(captionMode = value.lowercase()))
                "✅ Caption mode set to <b>$captionMode</b>."
            }
            key == "extra_hashtags" -> {
                saveOverrides(overrides.copy(extraHashtags = if (value.equals("none", true)) "" else value))
                "✅ Extra hashtags set to <code>${esc(extraHashtags.ifBlank { "(none)" })}</code>."
            }
            key == "quiet_hours" -> when {
                value.equals("none", true) -> {
                    saveOverrides(overrides.copy(quietHours = "none"))
                    "✅ Quiet hours <b>off</b>."
                }
                QueuePosterSupport.parseQuietHours(value) != null -> {
                    saveOverrides(overrides.copy(quietHours = value))
                    "✅ Quiet hours set to <b>${esc(value)}</b>."
                }
                else -> "Use <code>/set quiet_hours 23:30-07:00</code> or <code>/set quiet_hours none</code>."
            }
            key in listOf("channel", "target", "chat", "chat_id") -> setChannel(client, value, log)
            else -> usage
        }
    }

    private suspend fun setChannel(client: TelegramBotApiClient, value: String, log: (String, String) -> Unit): String {
        if (value.equals("reset", true) || value.equals("default", true)) {
            saveOverrides(overrides.copy(channel = null))
            return "✅ Posting channel back to <code>${esc(targetChatId.ifBlank { "(not set)" })}</code> (from the bot settings)."
        }
        val ref = QueuePosterSupport.parseChannelRef(value)
            ?: return "Use <code>/set channel @yourchannel</code> or the numeric id (<code>-1001234567890</code>)."
        val chat = try {
            client.getChat(ref)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return "⚠️ Not changed: Telegram can't find it (${esc(e.message.orEmpty())}). Add the bot to the channel as an admin first."
        }
        val chatId = chat.number("id")?.toString() ?: ref
        try {
            val me = client.getMe()
            val member = client.getChatMember(chatId, me.id)
            val status = member.text("status")
            val isChannel = chat.text("type") == "channel"
            val ok = if (isChannel) status == "creator" || (status == "administrator" && member.bool("can_post_messages"))
            else status == "creator" || status == "administrator" || status == "member"
            if (!ok) {
                return if (isChannel) "⚠️ Not changed: the bot must be an admin of the channel with the Post messages right."
                else "⚠️ Not changed: the bot must be a member of the group."
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return "⚠️ Not changed: I can't see my own role there (${esc(e.message.orEmpty())}). Make the bot an admin."
        }
        saveOverrides(overrides.copy(channel = chatId))
        log("INFO", "Posting channel changed to $chatId.")
        val title = chat.text("title") ?: chat.text("username") ?: ref
        return "✅ Posting to <b>${esc(title)}</b> (<code>$chatId</code>). Takes effect from the next drop."
    }

    // ---- posting ------------------------------------------------------------------------------

    private suspend fun flush(
        client: TelegramBotApiClient,
        count: Int,
        log: (String, String) -> Unit
    ): Int {
        val target = targets
        if (target.isEmpty()) {
            log("WARN", "Queue target chat is not configured; flush skipped.")
            return 0
        }
        val batch = queue.takeNext(count, config.shuffleQueue)
        if (batch.isEmpty()) return 0
        val (mediaPosts, legacyPosts) = batch.partition { it.media.isNotEmpty() }
        return flushMedia(client, target, mediaPosts, log) + flushLegacy(client, target, legacyPosts, log)
    }

    private suspend fun flushMedia(
        client: TelegramBotApiClient,
        target: List<String>,
        posts: List<QueuedPost>,
        log: (String, String) -> Unit
    ): Int {
        var sent = 0
        for ((index, post) in posts.withIndex()) {
            if (publishMedia(client, target, post, log)) sent += 1
            if (index < posts.size - 1) kotlinx.coroutines.delay(2_000L)
        }
        return sent
    }

    private suspend fun flushLegacy(
        client: TelegramBotApiClient,
        target: List<String>,
        posts: List<QueuedPost>,
        log: (String, String) -> Unit
    ): Int {
        var sent = 0
        for ((key, group) in posts.groupBy { it.fromChatId to it.mediaGroupId }) {
            if (copyGroup(client, target, key.first, key.second, group, log)) {
                sent += group.size
                group.forEach { queue.markPosted(it) }
                log("INFO", "Flushed ${group.size} post(s) from ${key.first} to ${target.joinToString(", ")}.")
            }
        }
        return sent
    }

    private suspend fun copyGroup(
        client: TelegramBotApiClient,
        targets: List<String>,
        fromChatId: String,
        mediaGroupId: String?,
        posts: List<QueuedPost>,
        log: (String, String) -> Unit
    ): Boolean {
        var delivered = 0
        var firstError: Exception? = null
        try {
            for (target in targets) {
                try {
                    if (mediaGroupId != null && posts.size > 1) {
                        client.copyMessages(target, fromChatId, posts.map { it.messageId })
                    } else {
                        posts.forEach { client.copyMessage(target, fromChatId, it.messageId) }
                    }
                    delivered += 1
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("ERROR", "Flush from $fromChatId to $target failed: ${e.message}")
                    if (firstError == null) firstError = e
                }
            }
        } catch (e: CancellationException) {
            // Already posted somewhere: do not queue it again and duplicate it on the next start.
            if (delivered == 0) posts.forEach { queue.release(it) }
            throw e
        }
        if (delivered == 0) {
            log("ERROR", "Flush failed for $fromChatId (kept in the queue): ${firstError?.message}")
            posts.forEach { queue.release(it) }
            return false
        }
        if (firstError != null) log("WARN", "Posted to $delivered of ${targets.size} targets; the rest were skipped to avoid duplicates.")
        return true
    }

    private suspend fun publishMedia(
        client: TelegramBotApiClient,
        targets: List<String>,
        post: QueuedPost,
        log: (String, String) -> Unit
    ): Boolean {
        val caption = QueuePosterSupport.buildCaption(post.caption, post.tags, captionMode, extraHashtags)
        val chunks = QueuePosterSupport.planSends(post.media)
        // Progress (chunks delivered per target) is persisted after every chunk, so a retry or a crash resumes
        // exactly where it stopped instead of re-sending chunks a chat already has.
        var cur = post
        var firstError: Exception? = null
        var anyPermanent = false
        try {
            for (target in targets) {
                var next = cur.sentChunks[target] ?: 0
                while (next < chunks.size) {
                    try {
                        sendChunk(client, target, chunks[next], if (next == 0) caption else "")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log("ERROR", "Could not post chunk ${next + 1}/${chunks.size} to $target: ${e.message}")
                        if (firstError == null) firstError = e
                        if (e is TelegramApiException && (e.code == 400 || e.code == 413)) anyPermanent = true
                        break
                    }
                    next += 1
                    cur = queue.updateInflight(cur, cur.copy(sentChunks = cur.sentChunks + (target to next)))
                }
                if (next >= chunks.size) log("INFO", "Posted ${post.media.size} media to $target.")
            }
        } catch (e: CancellationException) {
            queue.release(cur)
            throw e
        }
        val complete = targets.count { (cur.sentChunks[it] ?: 0) >= chunks.size }
        val progressed = cur.sentChunks.values.any { it > 0 }
        when {
            complete == targets.size -> {
                queue.markPosted(cur)
                return true
            }
            !progressed -> return handleMediaFailure(cur, firstError, log)
            anyPermanent || cur.partialRetries >= MAX_PARTIAL_RETRIES -> {
                // Telegram refuses part of it for good (or retries are used up): keep what was delivered, stop.
                log("WARN", "Posted to $complete of ${targets.size} targets; the rest could not be delivered and were given up.")
                queue.markPosted(cur)
                return true
            }
            else -> {
                log("WARN", "Posted to $complete of ${targets.size} targets; the remainder will be retried without re-sending what was delivered.")
                queue.release(cur.copy(partialRetries = cur.partialRetries + 1))
                return false
            }
        }
    }

    private fun handleMediaFailure(post: QueuedPost, error: Exception?, log: (String, String) -> Unit): Boolean {
        val rejected = error is TelegramApiException && (error.code == 400 || error.code == 413)
        when {
            rejected -> {
                log("ERROR", "Item rejected by Telegram, marked failed (use /retry): ${error?.message}")
                queue.markFailed(post)
            }
            error is TelegramApiException -> {
                log("ERROR", "Could not post item (kept in the queue): ${error.message}")
                queue.release(post)
            }
            else -> {
                log("ERROR", "Unexpected error posting item (kept in the queue): ${error?.message}")
                queue.release(post)
            }
        }
        return false
    }

    private suspend fun sendChunk(client: TelegramBotApiClient, target: String, chunk: List<MediaRef>, caption: String) {
        if (chunk.size == 1) {
            val m = chunk[0]
            val method = when (m.type) {
                "photo" -> "sendPhoto"
                "video" -> "sendVideo"
                else -> "sendDocument"
            }
            client.api(method, buildJsonObject {
                put("chat_id", target)
                put(m.type, m.fileId)
                if (caption.isNotEmpty()) put("caption", caption)
            })
            return
        }
        client.api("sendMediaGroup", buildJsonObject {
            put("chat_id", target)
            put("media", buildJsonArray {
                chunk.forEachIndexed { i, m ->
                    add(buildJsonObject {
                        put("type", m.type)
                        put("media", m.fileId)
                        if (i == 0 && caption.isNotEmpty()) put("caption", caption)
                    })
                }
            })
        })
    }

    // ---- persistence --------------------------------------------------------------------------

    private fun loadOverrides(): QueueOverrides = runCatching {
        if (settingsFile.exists()) json.decodeFromString(QueueOverrides.serializer(), settingsFile.readText())
        else QueueOverrides()
    }.getOrDefault(QueueOverrides())

    private fun saveOverrides(value: QueueOverrides) {
        overrides = value
        runCatching { settingsFile.writeText(json.encodeToString(QueueOverrides.serializer(), value)) }
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    companion object {
        const val ALBUM_DEBOUNCE_MS = 1_800L
        /** How often a partially delivered post is handed back before the remainder is given up. */
        const val MAX_PARTIAL_RETRIES = 3
    }
}
