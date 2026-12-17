package com.infinity.dailygroupmessenger.bot.forwarder

import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Reads and writes the forwarder's files without ever losing data silently. */
object ForwarderStateStore {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** [corruptCopy] is set when the file existed but could not be read; it was moved aside, not deleted. */
    data class Loaded(val state: ForwarderState, val corruptCopy: File? = null)

    /**
     * Loads the state. A missing file is an empty state. An unreadable file is renamed to
     * `<name>.corrupt-<timestamp>` (so the next save cannot overwrite it) and an empty state is returned.
     * Throws [IOException] when the unreadable file cannot be set aside, so it is never overwritten.
     */
    fun load(file: File, now: () -> Long = { System.currentTimeMillis() }): Loaded {
        if (!file.exists()) return Loaded(ForwarderState())
        val decoded = runCatching { json.decodeFromString(ForwarderState.serializer(), file.readText()) }
        decoded.getOrNull()?.let { return Loaded(it) }
        val copy = preserveCorrupt(file, now)
        return Loaded(ForwarderState(), copy)
    }

    fun preserveCorrupt(file: File, now: () -> Long = { System.currentTimeMillis() }): File {
        val copy = File(file.parentFile, file.name + ".corrupt-" + now())
        if (!file.renameTo(copy)) throw IOException("Could not set the unreadable file ${file.name} aside")
        return copy
    }

    /** Failure is returned, not swallowed, so the caller can report it. */
    fun save(file: File, state: ForwarderState): Result<Unit> =
        runCatching { writeAtomically(file, json.encodeToString(ForwarderState.serializer(), state)) }

    /** Writes to a temporary file and renames it over [file]; a crash leaves the old or the new file, never half. */
    fun writeAtomically(file: File, text: String) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text)
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
