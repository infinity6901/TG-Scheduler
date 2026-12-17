package com.infinity.dailygroupmessenger.bot.nativeengine.modules

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

/**
 * A queued post. Photo/video/document posts carry [media] (Telegram file ids) so they can be re-sent
 * without a "forwarded from" header; any other message is re-sent with `copyMessage`.
 */
@Serializable
data class QueuedPost(
    val fromChatId: String,
    val messageId: Long,
    val mediaGroupId: String? = null,
    val addedAtMs: Long = System.currentTimeMillis(),
    val media: List<MediaRef> = emptyList(),
    val caption: String = "",
    val tags: List<String> = emptyList(),
    val keys: List<String> = emptyList(),
    /**
     * Delivery progress of a media post: target chat id -> number of planned chunks already delivered there.
     * Persisted with the item so a retry after a partial failure (or a crash) resumes instead of re-sending.
     */
    val sentChunks: Map<String, Int> = emptyMap(),
    /** How many times a partially delivered post was handed back after a transient failure. */
    val partialRetries: Int = 0
)

@Serializable
private data class QueueState(
    val posts: List<QueuedPost> = emptyList(),
    val failed: List<QueuedPost> = emptyList(),
    val seenKeys: List<String> = emptyList(),
    val posted: Int = 0,
    /** Posts handed out for sending but not yet acknowledged; returned to the queue after a crash. */
    val inflight: List<QueuedPost> = emptyList()
)

data class QueueStats(
    val queued: Int,
    val queuedAlbums: Int,
    val queuedSingles: Int,
    val posted: Int,
    val failed: Int,
    val seenKeys: Int,
    val maxPending: Int = PostQueue.DEFAULT_MAX_PENDING,
    val persistFailed: Boolean = false
)

/** Outcome of [PostQueue.enqueueResult]. */
enum class EnqueueResult { ADDED, DUPLICATE, FULL, PERSIST_FAILED }

/**
 * Small JSON-file-backed queue for the Scheduled Queue Poster. Besides the pending posts it keeps a
 * failed list (items Telegram rejected) and a set of dedupe keys so the same media is never queued
 * twice. The file is read in either the current format or the older plain list of posts.
 */
class PostQueue(
    private val file: File,
    private val maxPending: Int = DEFAULT_MAX_PENDING,
    private val maxSeenKeys: Int = DEFAULT_MAX_SEEN_KEYS
) {

    /** Set when the queue file could not be read; it was preserved under this name and the queue started empty. */
    @Volatile
    var corruptBackupPath: String? = null
        private set

    /** True when the last write to disk failed: the in-memory state is ahead of the file. */
    @Volatile
    var persistFailed: Boolean = false
        private set

    /** Last persistence problem for admin-visible logging. */
    @Volatile
    var lastPersistError: String? = null
        private set

    private val json = Json { ignoreUnknownKeys = true }
    private val listSerializer = ListSerializer(QueuedPost.serializer())
    private val posts: MutableList<QueuedPost>
    private val failed: MutableList<QueuedPost>
    private val seenKeys: MutableSet<String>
    private val inflight: MutableList<QueuedPost>
    private var posted: Int

    init {
        val state = load()
        // Anything still in flight when the process died goes back to the front of the queue.
        posts = (state.inflight + state.posts).toMutableList()
        inflight = mutableListOf()
        failed = state.failed.toMutableList()
        seenKeys = LinkedHashSet(state.seenKeys)
        posted = state.posted
    }

    @Synchronized
    fun size(): Int = posts.size

    /** Adds [post] without a dedupe check. Returns false when the queue is full or the write to disk failed. */
    @Synchronized
    fun add(post: QueuedPost): Boolean {
        if (posts.size >= maxPending) return false
        posts.add(post)
        val newKeys = post.keys.filter { seenKeys.add(it) }
        if (!persist()) {
            posts.remove(post)
            seenKeys.removeAll(newKeys.toSet())
            return false
        }
        trimSeenKeys()
        return true
    }

    /** Adds [post] unless one of its dedupe keys was already queued or posted. Returns whether it was added. */
    @Synchronized
    fun enqueue(post: QueuedPost): Boolean = enqueueResult(post) == EnqueueResult.ADDED

    /** Like [enqueue] but says why nothing was added (duplicate, queue full, or the write failed). */
    @Synchronized
    fun enqueueResult(post: QueuedPost): EnqueueResult {
        if (post.keys.any { it in seenKeys }) return EnqueueResult.DUPLICATE
        if (posts.size >= maxPending) return EnqueueResult.FULL
        posts.add(post)
        post.keys.forEach { seenKeys.add(it) }
        if (!persist()) {
            posts.remove(post)
            post.keys.forEach { seenKeys.remove(it) }
            return EnqueueResult.PERSIST_FAILED
        }
        trimSeenKeys()
        return EnqueueResult.ADDED
    }

    /** Keeps the dedupe set bounded: the oldest keys (insertion order) are forgotten first. */
    private fun trimSeenKeys() {
        if (seenKeys.size <= maxSeenKeys) return
        val it = seenKeys.iterator()
        while (seenKeys.size > maxSeenKeys && it.hasNext()) {
            it.next()
            it.remove()
        }
        persist()
    }

    /**
     * Replaces the in-flight [old] post by [updated] (e.g. with new delivery progress) and persists it, so a
     * crash resumes from the recorded progress. Returns the post to use from now on.
     */
    @Synchronized
    fun updateInflight(old: QueuedPost, updated: QueuedPost): QueuedPost {
        val i = inflight.indexOf(old)
        if (i >= 0) inflight[i] = updated else inflight.add(updated)
        persist()
        return updated
    }

    @Synchronized
    fun snapshot(): List<QueuedPost> = posts.toList()

    @Synchronized
    fun takeNext(count: Int, shuffle: Boolean): List<QueuedPost> {
        val n = count.coerceAtLeast(1).coerceAtMost(posts.size)
        if (n == 0) return emptyList()
        val indices = posts.indices.toMutableList()
        if (shuffle) indices.shuffle()
        val chosenIndices = indices.take(n)
        val chosen = chosenIndices.map { posts[it] }
        chosenIndices.sortedDescending().forEach { posts.removeAt(it) }
        inflight.addAll(chosen)
        persist()
        return chosen
    }

    /** Puts a post whose send failed for a transient reason back at the front of the queue. */
    @Synchronized
    fun release(post: QueuedPost) {
        inflight.remove(post)
        posts.add(0, post)
        persist()
    }

    /** Parks a post Telegram rejected (bad or expired file id); `/retry` puts it back. */
    @Synchronized
    fun markFailed(post: QueuedPost) {
        inflight.remove(post)
        failed.add(post)
        persist()
    }

    @Synchronized
    fun markPosted(post: QueuedPost? = null) {
        if (post != null) inflight.remove(post)
        posted += 1
        persist()
    }

    @Synchronized
    fun requeueFailed(): Int {
        // Respect the cap: whatever does not fit stays in the failed list.
        val room = (maxPending - posts.size).coerceAtLeast(0)
        val moving = failed.take(room)
        posts.addAll(moving)
        repeat(moving.size) { failed.removeAt(0) }
        persist()
        return moving.size
    }

    /** Removes queued posts and forgets their dedupe keys so they can be queued again. */
    @Synchronized
    fun clear(): Int {
        val n = posts.size
        posts.forEach { p -> p.keys.forEach { seenKeys.remove(it) } }
        posts.clear()
        persist()
        return n
    }

    @Synchronized
    fun stats(): QueueStats {
        val albums = posts.count { it.mediaGroupId != null }
        return QueueStats(posts.size, albums, posts.size - albums, posted, failed.size, seenKeys.size, maxPending, persistFailed)
    }

    private fun load(): QueueState {
        if (!file.exists()) return QueueState()
        return try {
            val raw = file.readText()
            if (raw.trimStart().startsWith("[")) QueueState(posts = json.decodeFromString(listSerializer, raw))
            else json.decodeFromString(QueueState.serializer(), raw)
        } catch (e: Exception) {
            // Never silently discard a queue we could not read: keep the bytes for manual recovery.
            val backup = File(file.parentFile, file.name + ".corrupt-" + System.currentTimeMillis())
            val moved = runCatching { file.renameTo(backup) }.getOrDefault(false)
            corruptBackupPath = if (moved) backup.path else file.path
            lastPersistError = "Queue file unreadable (${e.message}); " +
                (if (moved) "preserved as ${backup.name}" else "could not be moved aside") + ", starting empty."
            QueueState()
        }
    }

    /** Atomically writes the state (temp file + rename). Returns false (and sets [persistFailed]) on failure. */
    private fun persist(): Boolean {
        return try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(
                json.encodeToString(
                    QueueState.serializer(),
                    QueueState(posts.toList(), failed.toList(), seenKeys.toList(), posted, inflight.toList())
                )
            )
            try {
                java.nio.file.Files.move(
                    tmp.toPath(), file.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE
                )
            } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
                java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
            persistFailed = false
            true
        } catch (e: Exception) {
            persistFailed = true
            lastPersistError = "Could not save the queue: ${e.message}"
            false
        }
    }

    companion object {
        const val DEFAULT_MAX_PENDING = 5_000
        const val DEFAULT_MAX_SEEN_KEYS = 50_000
    }
}
