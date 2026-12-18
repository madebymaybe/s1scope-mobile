package com.s1scope.mobile.data.backup

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupCryptoTest {

    // Low cost keeps the JVM tests fast; the algorithm is the same.
    private val cost = BackupCrypto.Argon2Cost(
        iterations = 1,
        memoryKib = 8 * 1024,
        parallelism = 1,
    )
    private val salt = ByteArray(BackupCrypto.SALT_BYTES) { it.toByte() }
    private val aad = "header-and-index".toByteArray()

    @Test
    fun `key derivation is deterministic for the same salt and password`() {
        val first = BackupCrypto.deriveKey("correct horse".toCharArray(), salt, cost)
        val second = BackupCrypto.deriveKey("correct horse".toCharArray(), salt, cost)
        val otherSalt = BackupCrypto.deriveKey(
            "correct horse".toCharArray(),
            ByteArray(BackupCrypto.SALT_BYTES) { (it + 1).toByte() },
            cost,
        )

        assertArrayEquals(first, second)
        assertFalse(first.contentEquals(otherSalt))
        assertTrue(first.size == BackupCrypto.KEY_BYTES)
    }

    @Test
    fun `chunk round trips with the same key and aad`() {
        val key = BackupCrypto.deriveKey("password".toCharArray(), salt, cost)
        val plaintext = "line one\nline two\n".toByteArray()

        val (nonce, ciphertext) = BackupCrypto.encryptChunk(key, aad, plaintext)
        val decrypted = BackupCrypto.decryptChunk(key, nonce, aad, ciphertext)

        assertArrayEquals(plaintext, decrypted)
        assertFalse(plaintext.contentEquals(ciphertext))
    }

    @Test
    fun `wrong key or tampered ciphertext fails authentication`() {
        val key = BackupCrypto.deriveKey("password".toCharArray(), salt, cost)
        val wrongKey = BackupCrypto.deriveKey("wrong".toCharArray(), salt, cost)
        val (nonce, ciphertext) = BackupCrypto.encryptChunk(key, aad, "secret".toByteArray())

        assertThrows(Exception::class.java) {
            BackupCrypto.decryptChunk(wrongKey, nonce, aad, ciphertext)
        }
        val tampered = ciphertext.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertThrows(Exception::class.java) {
            BackupCrypto.decryptChunk(key, nonce, aad, tampered)
        }
    }

    @Test
    fun `moving a chunk to another position fails because the aad binds it`() {
        val key = BackupCrypto.deriveKey("password".toCharArray(), salt, cost)
        val (nonce, ciphertext) = BackupCrypto.encryptChunk(key, aad, "chunk zero".toByteArray())

        assertThrows(Exception::class.java) {
            BackupCrypto.decryptChunk(key, nonce, "chunk one".toByteArray(), ciphertext)
        }
    }

    @Test
    fun `absurd argon2 parameters are rejected`() {
        assertFalse(BackupCrypto.Argon2Cost(iterations = 0).isAcceptable())
        assertFalse(BackupCrypto.Argon2Cost(memoryKib = 4 * 1024 * 1024).isAcceptable())
        assertFalse(BackupCrypto.Argon2Cost(parallelism = 64).isAcceptable())
        assertTrue(BackupCrypto.DEFAULT_COST.isAcceptable())
    }
}
