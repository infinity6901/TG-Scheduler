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
    val keys: List<String> = emptyList()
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
    val seenKeys: Int
)

/**
 * Small JSON-file-backed queue for the Scheduled Queue Poster. Besides the pending posts it keeps a
 * failed list (items Telegram rejected) and a set of dedupe keys so the same media is never queued
 * twice. The file is read in either the current format or the older plain list of posts.
 */
class PostQueue(private val file: File) {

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

    @Synchronized
    fun add(post: QueuedPost) {
        posts.add(post)
        post.keys.forEach { seenKeys.add(it) }
        persist()
    }

    /** Adds [post] unless one of its dedupe keys was already queued or posted. Returns whether it was added. */
    @Synchronized
    fun enqueue(post: QueuedPost): Boolean {
        if (post.keys.any { it in seenKeys }) return false
        posts.add(post)
        post.keys.forEach { seenKeys.add(it) }
        persist()
        return true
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
        val n = failed.size
        posts.addAll(failed)
        failed.clear()
        persist()
        return n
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
        return QueueStats(posts.size, albums, posts.size - albums, posted, failed.size, seenKeys.size)
    }

    private fun load(): QueueState = runCatching {
        if (!file.exists()) {
            QueueState()
        } else {
            val raw = file.readText()
            if (raw.trimStart().startsWith("[")) QueueState(posts = json.decodeFromString(listSerializer, raw))
            else json.decodeFromString(QueueState.serializer(), raw)
        }
    }.getOrDefault(QueueState())

    private fun persist() {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(
                json.encodeToString(
                    QueueState.serializer(),
                    QueueState(posts.toList(), failed.toList(), seenKeys.toList(), posted, inflight.toList())
                )
            )
            if (!tmp.renameTo(file)) file.writeText(tmp.readText())
        }
    }
}
