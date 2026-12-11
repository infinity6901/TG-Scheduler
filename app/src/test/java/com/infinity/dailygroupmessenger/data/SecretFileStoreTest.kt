package com.infinity.dailygroupmessenger.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.GeneralSecurityException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class SecretFileStoreTest {
    @get:Rule val folder = TemporaryFolder()

    private fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun storeWith(key: SecretKey) = SecretFileStore(SecretFileCodec { key })

    private val secret = "123456:ABC-very-secret-token"

    @Test
    fun roundTripKeepsTextAndHidesItOnDisk() {
        val store = storeWith(newKey())
        val file = File(folder.root, "cfg.json")
        store.write(file, """{"token":"$secret"}""")
        assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains(secret))
        val read = store.read(file)!!
        assertEquals("""{"token":"$secret"}""", read.text)
        assertFalse(read.wasPlaintext)
    }

    @Test
    fun legacyPlaintextIsReadAndFlagged() {
        val file = File(folder.root, "cfg.json").apply { writeText("""{"a":1}""") }
        val read = storeWith(newKey()).read(file)!!
        assertEquals("""{"a":1}""", read.text)
        assertTrue(read.wasPlaintext)
    }

    @Test
    fun rewritingAfterPlaintextMakesItEncrypted() {
        val store = storeWith(newKey())
        val file = File(folder.root, "cfg.json").apply { writeText(secret) }
        store.write(file, store.read(file)!!.text)
        assertFalse(store.read(file)!!.wasPlaintext)
        assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains(secret))
    }

    @Test
    fun missingFileReadsAsNull() {
        assertNull(storeWith(newKey()).read(File(folder.root, "none.json")))
    }

    @Test
    fun wrongKeyAndTamperingFail() {
        val file = File(folder.root, "cfg.json")
        storeWith(newKey()).write(file, secret)
        assertThrows(GeneralSecurityException::class.java) { storeWith(newKey()).read(file) }

        val key = newKey()
        storeWith(key).write(file, secret)
        val bytes = file.readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 1).toByte()
        file.writeBytes(bytes)
        assertThrows(GeneralSecurityException::class.java) { storeWith(key).read(file) }
    }

    @Test
    fun everyWriteUsesAFreshIv() {
        val store = storeWith(newKey())
        val a = File(folder.root, "a").also { store.write(it, secret) }.readBytes()
        val b = File(folder.root, "b").also { store.write(it, secret) }.readBytes()
        assertEquals(a.size, b.size)
        assertNotEquals(a.toList(), b.toList())
        assertArrayEquals(a.copyOfRange(0, 8), b.copyOfRange(0, 8))
    }
}
