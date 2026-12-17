package com.infinity.dailygroupmessenger.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-GCM encryption of small text files (config JSON holding bot tokens, API hashes and env values).
 * File layout: [MAGIC][12-byte IV][ciphertext + tag]. A file without [MAGIC] is legacy plaintext.
 */
class SecretFileCodec private constructor(
    private val decryptKey: (() -> SecretKey)?,
    private val key: () -> SecretKey
) {
    constructor(key: () -> SecretKey) : this(null, key)

    fun isEncrypted(bytes: ByteArray): Boolean =
        bytes.size > MAGIC.size + IV_BYTES && bytes.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)

    fun encrypt(text: String): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        return MAGIC + cipher.iv + cipher.doFinal(text.toByteArray(Charsets.UTF_8))
    }

    /** @throws java.security.GeneralSecurityException if the key is wrong or the data was altered. */
    fun decrypt(bytes: ByteArray): String {
        require(isEncrypted(bytes)) { "Not an encrypted file" }
        val ivEnd = MAGIC.size + IV_BYTES
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, (decryptKey ?: key)(), GCMParameterSpec(GCM_TAG_BITS, bytes, MAGIC.size, IV_BYTES))
        return String(cipher.doFinal(bytes, ivEnd, bytes.size - ivEnd), Charsets.UTF_8)
    }

    companion object {
        private val MAGIC = byteArrayOf('D'.code.toByte(), 'G'.code.toByte(), 'M'.code.toByte(), 'E'.code.toByte(), 'N'.code.toByte(), 'C'.code.toByte(), '1'.code.toByte(), 0)
        private const val IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val ALIAS = "dgm_secret_file_v1"

        /** Codec backed by a non-exportable Android Keystore key. */
        fun android(): SecretFileCodec =
            SecretFileCodec({ keystoreKey(create = false) }, { keystoreKey(create = true) })

        /**
         * Only encryption may create the Keystore key. Decrypting must never silently mint a new one:
         * that would make every existing file permanently unreadable after a transient lookup failure.
         */
        @Synchronized
        private fun keystoreKey(create: Boolean): SecretKey {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
            check(create) { "Secret-file Keystore key is missing" }
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            gen.init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            return gen.generateKey()
        }
    }
}

/** Reads and writes text files through a [SecretFileCodec], migrating legacy plaintext files. */
class SecretFileStore(private val codec: SecretFileCodec) {

    class Stored(val text: String, val wasPlaintext: Boolean)

    /** @return null when the file does not exist. */
    fun read(file: File): Stored? {
        if (!file.exists()) return null
        val bytes = file.readBytes()
        return if (codec.isEncrypted(bytes)) Stored(codec.decrypt(bytes), wasPlaintext = false)
        else Stored(String(bytes, Charsets.UTF_8), wasPlaintext = true)
    }

    fun write(file: File, text: String) {
        file.parentFile?.mkdirs()
        val encrypted = codec.encrypt(text)
        // Unique temp name: concurrent writers must never share (and corrupt) one temp file.
        val tmp = File(file.parentFile, "${file.name}.${System.nanoTime()}.tmp")
        tmp.writeBytes(encrypted)
        if (!tmp.renameTo(file)) {
            file.writeBytes(encrypted)
            check(tmp.delete() || !tmp.exists()) { "Unable to remove temporary file ${tmp.name}" }
        }
    }
}

/** Process-wide store for files that hold credentials. */
object SecretFiles {
    val store: SecretFileStore by lazy { SecretFileStore(SecretFileCodec.android()) }
}
