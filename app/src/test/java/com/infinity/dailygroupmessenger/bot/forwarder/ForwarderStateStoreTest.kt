package com.infinity.dailygroupmessenger.bot.forwarder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ForwarderStateStoreTest {

    private fun dir(): File = java.nio.file.Files.createTempDirectory("fwdstate").toFile().also { it.deleteOnExit() }

    @Test
    fun missingFileIsAnEmptyState() {
        val loaded = ForwarderStateStore.load(File(dir(), "state.json"))
        assertTrue(loaded.state.lastSeen.isEmpty())
        assertNull(loaded.corruptCopy)
    }

    @Test
    fun saveThenLoadRoundTrips() {
        val f = File(dir(), "state.json")
        val s = ForwarderState().markHandled(5, listOf(1L, 2L)).withCovered(5, 1, 2)
        assertTrue(ForwarderStateStore.save(f, s).isSuccess)
        assertFalse(File(f.parentFile, "state.json.tmp").exists())
        val back = ForwarderStateStore.load(f).state
        assertEquals(2L, back.lastSeen["5"])
        assertTrue(back.isCovered(5, 2))
    }

    @Test
    fun corruptFileIsKeptAsideNotOverwritten() {
        val f = File(dir(), "state.json")
        f.writeText("{ not json")
        val loaded = ForwarderStateStore.load(f) { 123L }
        assertTrue(loaded.state.lastSeen.isEmpty())
        val copy = loaded.corruptCopy
        assertNotNull(copy)
        assertEquals("state.json.corrupt-123", copy!!.name)
        assertEquals("{ not json", copy.readText())
        assertFalse(f.exists())
    }

    @Test
    fun saveFailureIsReported() {
        val parent = dir()
        val blocker = File(parent, "blocker").also { it.writeText("x") }
        // The parent "directory" is a regular file, so the write must fail.
        val r = ForwarderStateStore.save(File(blocker, "state.json"), ForwarderState())
        assertTrue(r.isFailure)
    }
}
