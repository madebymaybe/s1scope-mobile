package com.s1scope.mobile.data.backup

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.StringReader
import java.io.StringWriter
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryBackupContainerTest {

    private val cost = BackupCrypto.Argon2Cost(
        iterations = 1,
        memoryKib = 8 * 1024,
        parallelism = 1,
    )
    private val salt = ByteArray(BackupCrypto.SALT_BYTES) { it.toByte() }
    private val password = "backup-password"

    private fun encryptedHeaderLine(): String = JSONObject()
        .put("format", HistoryBackup.FORMAT)
        .put("version", HistoryBackup.VERSION)
        .put("encrypted", true)
        .put("cipher", "chacha20-poly1305")
        .put("kdf", "argon2id")
        .put("salt", Base64.getEncoder().encodeToString(salt))
        .put("argon2_iterations", cost.iterations)
        .put("argon2_memory_kib", cost.memoryKib)
        .put("argon2_parallelism", cost.parallelism)
        .toString()

    private fun seal(lines: List<String>, key: ByteArray, headerLine: String): String {
        val out = StringWriter()
        val writer = BufferedWriter(out)
        val sink = HistoryBackup.EncryptingLineSink(
            writer, key, headerLine.toByteArray()
        )
        lines.forEach(sink::write)
        sink.finish()
        writer.flush()
        return out.toString()
    }

    private fun open(
        payload: String,
        key: ByteArray,
        headerLine: String,
    ): HistoryBackup.LineReader = HistoryBackup.DecryptingLineReader(
        BufferedReader(StringReader(payload)),
        key,
        headerLine.toByteArray(),
    )

    private fun allLines(reader: HistoryBackup.LineReader): List<String> =
        generateSequence { reader.readLine() }.toList()

    @Test
    fun `encrypted lines round trip across several chunks`() {
        val header = encryptedHeaderLine()
        val key = HistoryBackup.deriveKey(password, salt, cost)
        val lines = listOf(
            """{"type":"meta"}""",
            "x".repeat(70_000),
            """{"type":"end"}""",
        )

        val payload = seal(lines, key, header)

        assertEquals(lines, allLines(open(payload, key, header)))
    }

    @Test
    fun `wrong password fails authentication`() {
        val header = encryptedHeaderLine()
        val key = HistoryBackup.deriveKey(password, salt, cost)
        val wrongKey = HistoryBackup.deriveKey("wrong", salt, cost)
        val payload = seal(listOf("""{"type":"meta"}"""), key, header)

        val reader = open(payload, wrongKey, header)

        assertThrows(BackupException::class.java) { reader.readLine() }
    }

    @Test
    fun `tampered chunk fails authentication`() {
        val header = encryptedHeaderLine()
        val key = HistoryBackup.deriveKey(password, salt, cost)
        val payload = seal(listOf("""{"type":"meta"}"""), key, header)
        val line = payload.trim()
        val separator = line.indexOf(' ')
        val nonce = line.substring(0, separator)
        val ciphertext = Base64.getDecoder().decode(line.substring(separator + 1))
        ciphertext[0] = (ciphertext[0].toInt() xor 1).toByte()
        val tampered = nonce + " " + Base64.getEncoder().encodeToString(ciphertext)

        val reader = open(tampered + "\n", key, header)

        assertThrows(BackupException::class.java) { reader.readLine() }
    }

    @Test
    fun `reordered chunks fail because the index is authenticated`() {
        val header = encryptedHeaderLine()
        val key = HistoryBackup.deriveKey(password, salt, cost)
        val payload = seal(listOf("a".repeat(70_000), "b".repeat(70_000)), key, header)
        val chunks = payload.trim().lines()
        assertEquals(2, chunks.size)
        val reordered = chunks[1] + "\n" + chunks[0] + "\n"

        val reader = open(reordered, key, header)

        assertThrows(BackupException::class.java) { reader.readLine() }
    }

    @Test
    fun `plain header parses and encrypted header carries validated parameters`() {
        val plain = HistoryBackup.headerJson(encrypted = false, salt = null).toString()
        val plainHeader = HistoryBackup.parseHeader(plain)
        assertFalse(plainHeader.encrypted)
        assertEquals(null, plainHeader.salt)

        val encrypted = HistoryBackup.parseHeader(encryptedHeaderLine())
        assertTrue(encrypted.encrypted)
        assertEquals(cost, encrypted.cost)
        assertEquals(salt.toList(), encrypted.salt!!.toList())
    }

    @Test
    fun `malformed or unsupported headers are rejected`() {
        assertThrows(BackupException::class.java) {
            HistoryBackup.parseHeader("not json")
        }
        assertThrows(BackupException::class.java) {
            HistoryBackup.parseHeader(
                JSONObject()
                    .put("format", HistoryBackup.FORMAT)
                    .put("version", 99)
                    .put("encrypted", false)
                    .toString()
            )
        }
        assertThrows(BackupException::class.java) {
            HistoryBackup.parseHeader(
                JSONObject(encryptedHeaderLine())
                    .put("argon2_memory_kib", 1024 * 1024 * 1024)
                    .toString()
            )
        }
    }
}
