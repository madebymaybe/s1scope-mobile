package com.s1scope.mobile.data.backup

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupRowCodecTest {

    private val columns = mapOf(
        "scooter_id" to "TEXT",
        "sequence" to "INTEGER",
        "speed_kmh" to "REAL",
        "payload" to "BLOB",
        "received_at" to "INTEGER",
    )

    @Test
    fun `values are typed from the real schema and unknown keys are ignored`() {
        val row = JSONObject()
            .put("scooter_id", "abc")
            .put("sequence", 42)
            .put("speed_kmh", 21.5)
            .put("received_at", 1234L)
            .put("payload", "AAECAw==")
            .put("evil; DROP TABLE rides", "x")

        val values = BackupRowCodec.toValues(row, columns, skip = emptySet())

        assertEquals("abc", values["scooter_id"])
        assertEquals(42L, values["sequence"])
        assertEquals(21.5, values["speed_kmh"])
        assertEquals(1234L, values["received_at"])
        assertArrayEquals(byteArrayOf(0, 1, 2, 3), values["payload"] as ByteArray)
        assertTrue("unknown column must not pass through", "evil; DROP TABLE rides" !in values)
    }

    @Test
    fun `skipped columns are dropped and nulls are preserved`() {
        val row = JSONObject()
            .put("scooter_id", "abc")
            .put("sequence", 1)
            .put("speed_kmh", JSONObject.NULL)

        val values = BackupRowCodec.toValues(row, columns, skip = setOf("sequence"))

        assertTrue("sequence" !in values)
        assertTrue(values.containsKey("speed_kmh"))
        assertNull(values["speed_kmh"])
    }

    @Test
    fun `malformed blob fails with a backup error`() {
        val row = JSONObject().put("payload", "not base64!!")
        assertThrows(BackupException::class.java) {
            BackupRowCodec.toValues(row, columns, skip = emptySet())
        }
    }

    @Test
    fun `charging telemetry columns survive backup row decoding with numeric types`() {
        val chargingColumns = mapOf(
            "speed_kmh" to "REAL",
            "battery_current_a" to "REAL",
            "charging_current_a" to "REAL",
            "charging_voltage_v" to "REAL",
            "pack_temperature_c" to "REAL",
            "wall_ms" to "INTEGER",
        )
        val row = JSONObject()
            .put("speed_kmh", 0.0)
            .put("battery_current_a", 11.25)
            .put("charging_current_a", 11.25)
            .put("charging_voltage_v", 52.4)
            .put("pack_temperature_c", 30.5)
            .put("wall_ms", 1797531097307L)

        val values = BackupRowCodec.toValues(row, chargingColumns, skip = emptySet())

        assertEquals(0.0, values["speed_kmh"])
        assertEquals(11.25, values["battery_current_a"])
        assertEquals(11.25, values["charging_current_a"])
        assertEquals(52.4, values["charging_voltage_v"])
        assertEquals(30.5, values["pack_temperature_c"])
        assertEquals(1797531097307L, values["wall_ms"])
    }
}
