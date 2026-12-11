package com.infinity.dailygroupmessenger.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Holds the per-account TDLib database encryption keys.
 *
 * Each 32-byte random key is encrypted (AES-GCM) with a non-exportable Android Keystore key and only
 * the ciphertext is written to disk (`db.key.enc`), so copying the app's files does not reveal the key.
 * A legacy plaintext `db.key` is migrated and removed.
 */
object DbKeyVault {

    class Loaded(val key: ByteArray, val fresh: Boolean)

    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val WRAP_ALIAS = "dgm_dbkey_wrap_v1"
    private const val GCM_TAG_BITS = 128
    private const val IV_BYTES = 12
    private const val KEY_BYTES = 32

    /**
     * @return the key; `fresh == true` means a NEW key had to be created (none existed, or the stored
     * one could not be decrypted), so any pre-existing TDLib database can no longer be opened.
     */
    @Synchronized
    fun loadOrCreate(accountDir: File): Loaded {
        accountDir.mkdirs()
        val enc = File(accountDir, "db.key.enc")
        val legacy = File(accountDir, "db.key")

        if (enc.exists()) {
            val key = runCatching { decrypt(enc.readBytes()) }.getOrNull()
            if (key != null && key.size == KEY_BYTES) return Loaded(key, fresh = false)
            deleteFile(enc, "unreadable encrypted database key")
        } else if (legacy.exists() && legacy.length() == KEY_BYTES.toLong()) {
            val key = legacy.readBytes()
            enc.writeBytes(encrypt(key))
            legacy.writeBytes(ByteArray(KEY_BYTES))
            deleteFile(legacy, "migrated legacy database key")
            return Loaded(key, fresh = false)
        }

        deleteIfPresent(legacy, "invalid legacy database key")
        val key = ByteArray(KEY_BYTES).also { SecureRandom().nextBytes(it) }
        enc.writeBytes(encrypt(key))
        return Loaded(key, fresh = true)
    }

    private fun deleteIfPresent(file: File, description: String) {
        if (file.exists()) deleteFile(file, description)
    }

    private fun deleteFile(file: File, description: String) {
        check(file.delete()) { "Unable to delete $description" }
    }

    private fun wrapKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(WRAP_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                WRAP_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, wrapKey())
        return cipher.iv + cipher.doFinal(plain)
    }

    private fun decrypt(blob: ByteArray): ByteArray {
        require(blob.size > IV_BYTES) { "Key blob too short" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            wrapKey(),
            GCMParameterSpec(GCM_TAG_BITS, blob.copyOfRange(0, IV_BYTES))
        )
        return cipher.doFinal(blob.copyOfRange(IV_BYTES, blob.size))
    }
}
