package com.s1scope.mobile.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Wraps the phone's X25519 identity private key at rest with an Android
 * Keystore AES-256-GCM key (SECURITY_CONTRACT.md: "Keep them in app-private
 * storage encrypted by an Android Keystore AES-256-GCM wrapping key.
 * Keystore-backed X25519 support is not assumed.").
 *
 * The stored form is `v1:<base64(iv)>:<base64(ciphertext+tag)>`. The wrapping
 * key never leaves the Keystore; the raw X25519 scalar only exists in memory
 * while a stream proof or batch decryption needs it. A failure to unwrap
 * (e.g. the Keystore entry was wiped) fails closed rather than silently
 * generating a new identity, which would unbind the relay registration.
 */
object KeystoreIdentityCipher {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "s1scope_identity_wrap_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    const val PREFIX = "v1:"

    /** True when [stored] is in the wrapped format (vs legacy plain hex). */
    fun isWrapped(stored: String): Boolean = stored.startsWith(PREFIX)

    fun wrap(plaintext: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, wrappingKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext)
        return PREFIX +
            Base64.encodeToString(iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(ciphertext, Base64.NO_WRAP)
    }

    fun unwrap(stored: String): ByteArray {
        require(isWrapped(stored)) { "not a wrapped identity value" }
        val parts = stored.substring(PREFIX.length).split(":")
        require(parts.size == 2) { "malformed wrapped identity value" }
        val iv = Base64.decode(parts[0], Base64.NO_WRAP)
        val ciphertext = Base64.decode(parts[1], Base64.NO_WRAP)
        require(iv.size == IV_BYTES) { "malformed wrapped identity IV" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, wrappingKey(), GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(ciphertext)
    }

    private fun wrappingKey(): SecretKey {
        val keystore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keystore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }
}
