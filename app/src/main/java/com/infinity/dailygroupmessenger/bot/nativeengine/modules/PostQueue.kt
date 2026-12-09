package com.infinity.dailygroupmessenger.bot.nativeengine.modules

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class QueuedPost(
    val fromChatId: String,
    val messageId: Long,
    val mediaGroupId: String? = null,
    val addedAtMs: Long = System.currentTimeMillis()
)

/**
 * Small JSON-file-backed FIFO queue for the Scheduled Queue Poster. JSON keeps the module
 * dependency-free and unit-testable; it is persisted atomically enough for a personal bot and
 * survives process restarts.
 */
class PostQueue(private val file: File) {

    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(QueuedPost.serializer())
    private var posts: MutableList<QueuedPost> = load()

    @Synchronized
    fun size(): Int = posts.size

    @Synchronized
    fun add(post: QueuedPost) {
        posts.add(post)
        persist()
    }

    @Synchronized
    fun snapshot(): List<QueuedPost> = posts.toList()

    @Synchronized
    fun takeNext(count: Int, shuffle: Boolean): List<QueuedPost> {
        val n = count.coerceAtLeast(1).coerceAtMost(posts.size)
        if (n == 0) return emptyList()
        val indices = posts.indices.toMutableList()
        if (shuffle) indices.shuffle()
        val chosenIndices = indices.take(n).sortedDescending()
        val chosen = chosenIndices.map { posts[it] }
        chosenIndices.forEach { posts.removeAt(it) }
        persist()
        return chosen
    }

    @Synchronized
    fun clear(): Int {
        val n = posts.size
        posts.clear()
        persist()
        return n
    }

    private fun load(): MutableList<QueuedPost> = runCatching {
        if (!file.exists()) mutableListOf()
        else json.decodeFromString(serializer, file.readText()).toMutableList()
    }.getOrDefault(mutableListOf())

    private fun persist() {
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(json.encodeToString(serializer, posts))
        }
    }
}
