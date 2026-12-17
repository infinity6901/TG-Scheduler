package com.infinity.dailygroupmessenger.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException

class ImportSupportTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun acceptsPlainPythonFileNames() {
        assertEquals("helper.py", ImportSupport.sanitizeHelperName("helper.py"))
        assertEquals("my-util_2.py", ImportSupport.sanitizeHelperName("  my-util_2.py "))
    }

    @Test
    fun rejectsTraversalAndUnsafeNames() {
        listOf(
            "../script.py", "../../bots_config.json", "/etc/passwd.py", "a/b.py", "a\\b.py",
            "..py", ".hidden.py", "evil\u0000.py", "line\nbreak.py", "tab\t.py", "helper.txt", "", "   "
        ).forEach { assertNull("should reject '$it'", ImportSupport.sanitizeHelperName(it)) }
        assertNull(ImportSupport.sanitizeHelperName(null))
        assertNull(ImportSupport.sanitizeHelperName("a".repeat(120) + ".py"))
    }

    @Test
    fun containmentCatchesEscapes() {
        val dir = tmp.newFolder("extra")
        assertTrue(ImportSupport.isInside(dir, File(dir, "ok.py")))
        assertFalse(ImportSupport.isInside(dir, File(dir, "../outside.py")))
    }

    @Test
    fun copyBoundedWritesAtomicallyAndEnforcesLimit() {
        val target = File(tmp.newFolder("x"), "a.py")
        target.writeText("old")
        val written = ImportSupport.copyBounded(ByteArrayInputStream("new content".toByteArray()), target, 100)
        assertEquals(11L, written)
        assertEquals("new content", target.readText())

        try {
            ImportSupport.copyBounded(ByteArrayInputStream(ByteArray(200)), target, 100)
            fail("oversized input must be rejected")
        } catch (_: IOException) {
        }
        assertEquals("existing file must survive a failed import", "new content", target.readText())
        assertEquals(listOf("a.py"), target.parentFile!!.list()!!.toList())
    }

    @Test
    fun readTextBoundedRejectsOversizedEnv() {
        assertEquals("A=1", ImportSupport.readTextBounded(ByteArrayInputStream("A=1".toByteArray()), 10))
        try {
            ImportSupport.readTextBounded(ByteArrayInputStream(ByteArray(50)), 10)
            fail("oversized input must be rejected")
        } catch (_: IOException) {
        }
    }
}
