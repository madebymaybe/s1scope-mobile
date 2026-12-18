package com.s1scope.mobile.data.backup

import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters

/** Thrown for any backup/restore problem; the message is safe to show in the UI. */
class BackupException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Password-based encryption for history backups:
 * Argon2id key derivation ([Argon2Cost]) + ChaCha20-Poly1305.
 *
 * The parameter choices follow SECURITY_CONTRACT.md ("History backup"): a
 * libsodium-compatible Argon2id derivation with a random salt, and
 * ChaCha20-Poly1305 with a random per-chunk nonce. The exported file never
 * contains the password or the derived key.
 */
object BackupCrypto {
    const val KEY_BYTES = 32
    const val SALT_BYTES = 16
    const val NONCE_BYTES = 12

    /** Argon2id cost; the interactive default from the security contract. */
    data class Argon2Cost(
        val iterations: Int = 3,
        val memoryKib: Int = 64 * 1024,
        val parallelism: Int = 1,
    ) {
        /** Rejects absurd values from a malicious/corrupt file header. */
        fun isAcceptable(): Boolean =
            iterations in 1..10 &&
                memoryKib in 8 * 1024..256 * 1024 &&
                parallelism in 1..4
    }

    val DEFAULT_COST = Argon2Cost()

    private val random = SecureRandom()

    fun randomBytes(count: Int): ByteArray = ByteArray(count).also(random::nextBytes)

    /** Derives a 32-byte key. The caller must wipe the result when done. */
    fun deriveKey(
        password: CharArray,
        salt: ByteArray,
        cost: Argon2Cost = DEFAULT_COST,
    ): ByteArray {
        require(cost.isAcceptable()) { "invalid Argon2 cost" }
        val parameters = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withIterations(cost.iterations)
            .withMemoryAsKB(cost.memoryKib)
            .withParallelism(cost.parallelism)
            .withSalt(salt)
            .build()
        val generator = Argon2BytesGenerator().apply { init(parameters) }
        val key = ByteArray(KEY_BYTES)
        generator.generateBytes(password, key)
        return key
    }

    /**
     * Encrypts one chunk. Returns the random nonce and the ciphertext (which
     * includes the Poly1305 tag). [aad] binds the chunk to the file header and
     * its position so chunks cannot be reordered or moved between files.
     */
    fun encryptChunk(key: ByteArray, aad: ByteArray, plaintext: ByteArray): Pair<ByteArray, ByteArray> {
        val nonce = randomBytes(NONCE_BYTES)
        val cipher = ChaCha20Poly1305.encrypt(key, nonce, aad, plaintext)
        return nonce to cipher
    }

    /** Decrypts one chunk; a wrong key or any tampering fails authentication. */
    fun decryptChunk(
        key: ByteArray,
        nonce: ByteArray,
        aad: ByteArray,
        ciphertext: ByteArray,
    ): ByteArray {
        require(nonce.size == NONCE_BYTES) { "invalid nonce" }
        return ChaCha20Poly1305.decrypt(key, nonce, aad, ciphertext)
    }

    private object ChaCha20Poly1305 {
        private const val TRANSFORMATION = "ChaCha20-Poly1305"
        private const val KEY_ALGORITHM = "ChaCha20"

        fun encrypt(
            key: ByteArray,
            nonce: ByteArray,
            aad: ByteArray,
            plaintext: ByteArray,
        ): ByteArray {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(key, KEY_ALGORITHM),
                IvParameterSpec(nonce),
            )
            cipher.updateAAD(aad)
            return cipher.doFinal(plaintext)
        }

        fun decrypt(
            key: ByteArray,
            nonce: ByteArray,
            aad: ByteArray,
            ciphertext: ByteArray,
        ): ByteArray {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, KEY_ALGORITHM),
                IvParameterSpec(nonce),
            )
            cipher.updateAAD(aad)
            return cipher.doFinal(ciphertext)
        }
    }

    /** True when a failed decryption is an authentication failure (bad password/tamper). */
    fun isAuthenticationFailure(error: Throwable): Boolean =
        error is GeneralSecurityException ||
            error is javax.crypto.AEADBadTagException
}
