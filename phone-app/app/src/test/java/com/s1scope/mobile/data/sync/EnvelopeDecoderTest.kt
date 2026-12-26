package com.s1scope.mobile.data.sync

import com.google.protobuf.ByteString
import com.olaha.protocol.BatchEnvelope
import com.olaha.protocol.DevEnvelope
import com.olaha.protocol.RelayAuth
import com.olaha.protocol.FieldValue
import com.olaha.protocol.RecordCodec
import com.olaha.protocol.RecordFormatException
import com.olaha.protocol.RecordKind
import com.olaha.protocol.RecordPayload
import com.olaha.protocol.SampleField
import com.olaha.protocol.SampleFieldId
import com.olaha.protocol.ScooterId
import com.olaha.protocol.TelemetryRecord
import com.olaha.sync.v1.EncryptedBatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class EnvelopeDecoderTest {

    private val crypto = com.olaha.protocol.SodiumCrypto()

    private inline fun <reified T : Throwable> expectThrows(block: () -> Unit) {
        try {
            block()
            fail("expected ${T::class.java.simpleName}")
        } catch (error: Throwable) {
            if (error !is T) throw error
        }
    }

    private val scooter = ScooterId(ByteArray(ScooterId.LENGTH) { (it + 1).toByte() })

    private fun sample(sequence: Long): TelemetryRecord = TelemetryRecord(
        kind = RecordKind.SAMPLE,
        scooterId = scooter,
        sequence = sequence,
        monotonicNanos = sequence * 10,
        wallClockMillis = 1_000 + sequence,
        payload = RecordPayload.Sample(
            listOf(
                SampleField(SampleFieldId.SPEED_KMH, FieldValue.F64(21.5)),
                SampleField(SampleFieldId.BATTERY_PERCENT, FieldValue.F64(88.0)),
                SampleField(SampleFieldId.PACK_VOLTAGE, FieldValue.F64(51.2)),
                SampleField(SampleFieldId.ODOMETER_KM, FieldValue.F64(1234.5)),
                SampleField(SampleFieldId.CHARGING, FieldValue.Bool(false)),
            ),
        ),
    )

    private fun sampleWithFields(sequence: Long, fields: List<SampleField>): TelemetryRecord =
        TelemetryRecord(
            kind = RecordKind.SAMPLE,
            scooterId = scooter,
            sequence = sequence,
            monotonicNanos = sequence * 10,
            wallClockMillis = 1_000 + sequence,
            payload = RecordPayload.Sample(fields),
        )

    private fun batch(records: List<TelemetryRecord>, envelopeVersion: Int = DevEnvelope.VERSION) =
        EncryptedBatch.newBuilder()
            .setBatchId(ByteString.copyFromUtf8("batch"))
            .setScooterId(ByteString.copyFrom(scooter.bytes))
            .setPhoneId(ByteString.copyFrom(ByteArray(16)))
            .setFirstSequence(records.minOf { it.sequence })
            .setLastSequence(records.maxOf { it.sequence })
            .setCiphertext(ByteString.copyFrom(DevEnvelope.encode(records)))
            .setEnvelopeVersion(envelopeVersion)
            .build()

    @Test
    fun `dev envelope decodes to samples with flattened fields`() {
        val decoded = EnvelopeDecoder.decode(batch(listOf(sample(7))))

        assertEquals(1, decoded.size)
        val record = decoded[0]
        assertEquals(7L, record.sequence)
        assertEquals(RecordKind.SAMPLE.code, record.kind)
        assertEquals(1_007L, record.wallClockMillis)
        assertEquals(21.5, record.speedKmh!!, 0.0)
        assertEquals(88.0, record.batteryPercent!!, 0.0)
        assertEquals(51.2, record.packVoltage!!, 0.0)
        // The odometer lives inside the payload; the ledger must persist it.
        assertEquals(1234.5, record.odometerKm!!, 1e-9)
        // This sample carries no GPS fields: no location is stored.
        assertNull(record.latitudeDeg)
        assertNull(record.longitudeDeg)
        // ...and no estimator inputs: they stay null (delta records omit them).
        assertNull(record.batteryCurrentA)
        assertNull(record.chargingCurrentA)
        assertNull(record.chargingVoltageV)
        assertNull(record.packTemperatureC)
        assertTrue(record.scooterId.contentEquals(scooter.bytes))

        // The stored payload is the canonical record body and round-trips.
        assertEquals(sample(7), RecordCodec.decodeBody(record.payload))
    }

    @Test
    fun `multiple records keep their order and sequences`() {
        val decoded = EnvelopeDecoder.decode(batch(listOf(sample(1), sample(2), sample(3))))
        assertEquals(listOf(1L, 2L, 3L), decoded.map { it.sequence })
    }

    @Test
    fun `gap records are stored too but carry no sample values`() {
        val gap = TelemetryRecord(
            kind = RecordKind.GAP,
            scooterId = scooter,
            sequence = 5,
            monotonicNanos = 50,
            wallClockMillis = 2_000,
            payload = RecordPayload.Gap(3, 4, com.olaha.protocol.GapReason.QUEUE_EVICTION),
        )
        val decoded = EnvelopeDecoder.decode(batch(listOf(gap)))
        assertEquals(RecordKind.GAP.code, decoded[0].kind)
        assertNull(decoded[0].speedKmh)
        assertNull(decoded[0].batteryPercent)
        assertNull(decoded[0].packVoltage)
        assertNull(decoded[0].odometerKm)
        assertNull(decoded[0].latitudeDeg)
        assertNull(decoded[0].longitudeDeg)
        assertNull(decoded[0].batteryCurrentA)
        assertNull(decoded[0].chargingCurrentA)
        assertNull(decoded[0].chargingVoltageV)
        assertNull(decoded[0].packTemperatureC)
    }

    @Test
    fun `estimator fields in the payload are decoded onto the record`() {
        val record = sampleWithFields(
            11,
            listOf(
                // Protocol signs: battery current − while discharging,
                // charger output >= 0 while charging.
                SampleField(SampleFieldId.BATTERY_CURRENT, FieldValue.F64(-7.5)),
                SampleField(SampleFieldId.CHARGING_CURRENT_A, FieldValue.F64(8.5)),
                SampleField(SampleFieldId.CHARGING_VOLTAGE_V, FieldValue.F64(54.2)),
                SampleField(SampleFieldId.PACK_TEMPERATURE_C, FieldValue.F64(29.0)),
            ),
        )

        val decoded = EnvelopeDecoder.toSyncedRecord(record)
        assertEquals(-7.5, decoded.batteryCurrentA!!, 0.0)
        assertEquals(8.5, decoded.chargingCurrentA!!, 0.0)
        assertEquals(54.2, decoded.chargingVoltageV!!, 0.0)
        assertEquals(29.0, decoded.packTemperatureC!!, 0.0)
        // ...and through a whole batch, not just the single-record mapping.
        val batched = EnvelopeDecoder.decode(batch(listOf(record)))[0]
        assertEquals(-7.5, batched.batteryCurrentA!!, 0.0)
        assertEquals(29.0, batched.packTemperatureC!!, 0.0)
    }

    @Test
    fun `an integer-encoded battery current is decoded too`() {
        val record = sampleWithFields(
            12,
            listOf(
                SampleField(SampleFieldId.BATTERY_CURRENT, FieldValue.I64(-6)),
                SampleField(SampleFieldId.CHARGING_CURRENT_A, FieldValue.I64(4)),
            ),
        )
        val decoded = EnvelopeDecoder.toSyncedRecord(record)
        assertEquals(-6.0, decoded.batteryCurrentA!!, 0.0)
        assertEquals(4.0, decoded.chargingCurrentA!!, 0.0)
    }

    @Test
    fun `absent non-numeric and non-finite estimator fields stay null`() {
        val record = sampleWithFields(
            13,
            listOf(
                // A delta record that mentions the field only to clear it.
                SampleField(SampleFieldId.BATTERY_CURRENT, FieldValue.Null),
                // Wrong wire types are ignored, never coerced.
                SampleField(SampleFieldId.CHARGING_CURRENT_A, FieldValue.Bool(true)),
                SampleField(SampleFieldId.CHARGING_VOLTAGE_V, FieldValue.Str("58")),
                // Non-finite values must not reach the ledger/estimator.
                SampleField(SampleFieldId.PACK_TEMPERATURE_C, FieldValue.F64(Double.NaN)),
            ),
        )
        val decoded = EnvelopeDecoder.toSyncedRecord(record)
        assertNull(decoded.batteryCurrentA)
        assertNull(decoded.chargingCurrentA)
        assertNull(decoded.chargingVoltageV)
        assertNull(decoded.packTemperatureC)

        val infinite = sampleWithFields(
            14,
            listOf(
                SampleField(
                    SampleFieldId.BATTERY_CURRENT,
                    FieldValue.F64(Double.POSITIVE_INFINITY),
                ),
            ),
        )
        assertNull(EnvelopeDecoder.toSyncedRecord(infinite).batteryCurrentA)
    }

    @Test
    fun `a valid GPS fix in the payload is decoded onto the record`() {
        val record = sampleWithFields(
            9,
            listOf(
                SampleField(SampleFieldId.SPEED_KMH, FieldValue.F64(21.5)),
                SampleField(SampleFieldId.LATITUDE_DEG, FieldValue.F64(16.991393)),
                SampleField(SampleFieldId.LONGITUDE_DEG, FieldValue.F64(73.308865)),
            ),
        )

        val decoded = EnvelopeDecoder.toSyncedRecord(record)
        assertEquals(16.991393, decoded.latitudeDeg!!, 1e-9)
        assertEquals(73.308865, decoded.longitudeDeg!!, 1e-9)
        // ...and through a whole batch, not just the single-record mapping.
        assertEquals(16.991393, EnvelopeDecoder.decode(batch(listOf(record)))[0].latitudeDeg!!, 1e-9)
    }

    @Test
    fun `an absent or partial GPS fix stores no location`() {
        val partials = listOf(
            // Latitude only.
            listOf(SampleField(SampleFieldId.LATITUDE_DEG, FieldValue.F64(16.991393))),
            // Longitude only.
            listOf(SampleField(SampleFieldId.LONGITUDE_DEG, FieldValue.F64(73.308865))),
            // Neither field (a normal pre-GPS sample).
            listOf(SampleField(SampleFieldId.SPEED_KMH, FieldValue.F64(21.5))),
        )
        for (fields in partials) {
            val decoded = EnvelopeDecoder.toSyncedRecord(sampleWithFields(1, fields))
            assertNull("fields=$fields", decoded.latitudeDeg)
            assertNull("fields=$fields", decoded.longitudeDeg)
        }
    }

    @Test
    fun `an invalid GPS fix stores no location at all`() {
        val invalidFixes = listOf(
            91.0 to 73.308865, // latitude out of range
            -90.5 to 73.308865,
            16.991393 to 181.0, // longitude out of range
            16.991393 to -180.5,
            Double.NaN to 73.308865, // non-finite
            16.991393 to Double.POSITIVE_INFINITY,
            0.0 to 0.0, // the "no fix" default pair
            -0.0 to -0.0,
        )
        for ((latitude, longitude) in invalidFixes) {
            val decoded = EnvelopeDecoder.toSyncedRecord(
                sampleWithFields(
                    1,
                    listOf(
                        SampleField(SampleFieldId.LATITUDE_DEG, FieldValue.F64(latitude)),
                        SampleField(SampleFieldId.LONGITUDE_DEG, FieldValue.F64(longitude)),
                    ),
                ),
            )
            assertNull("lat=$latitude lon=$longitude", decoded.latitudeDeg)
            assertNull("lat=$latitude lon=$longitude", decoded.longitudeDeg)
        }
    }

    @Test
    fun `boundary coordinates are a valid fix, a single zero axis is not the no-fix pair`() {
        for ((latitude, longitude) in listOf(90.0 to 180.0, -90.0 to -180.0, 0.0 to 73.308865, 16.991393 to 0.0)) {
            val decoded = EnvelopeDecoder.toSyncedRecord(
                sampleWithFields(
                    1,
                    listOf(
                        SampleField(SampleFieldId.LATITUDE_DEG, FieldValue.F64(latitude)),
                        SampleField(SampleFieldId.LONGITUDE_DEG, FieldValue.F64(longitude)),
                    ),
                ),
            )
            assertEquals("lat=$latitude lon=$longitude", latitude, decoded.latitudeDeg!!, 0.0)
            assertEquals("lat=$latitude lon=$longitude", longitude, decoded.longitudeDeg!!, 0.0)
        }
    }

    @Test
    fun `an integer-encoded odometer is decoded too`() {
        val record = sample(1).let { original ->
            TelemetryRecord(
                kind = original.kind,
                scooterId = original.scooterId,
                sequence = original.sequence,
                monotonicNanos = original.monotonicNanos,
                wallClockMillis = original.wallClockMillis,
                payload = RecordPayload.Sample(
                    listOf(SampleField(SampleFieldId.ODOMETER_KM, FieldValue.I64(42))),
                ),
            )
        }

        assertEquals(42.0, EnvelopeDecoder.toSyncedRecord(record).odometerKm!!, 0.0)
    }

    @Test
    fun `unknown envelope version is rejected`() {
        try {
            EnvelopeDecoder.decode(batch(listOf(sample(1)), envelopeVersion = 99))
            fail("expected RecordFormatException")
        } catch (expected: RecordFormatException) {
            assertTrue(expected.message!!.contains("99"))
        }
    }

    @Test
    fun `corrupt ciphertext is rejected`() {
        val good = batch(listOf(sample(1)))
        val corrupt = good.toBuilder()
            .setCiphertext(ByteString.copyFrom(byteArrayOf(1, 2, 3, 4)))
            .build()
        try {
            EnvelopeDecoder.decode(corrupt)
            fail("expected RecordFormatException")
        } catch (expected: RecordFormatException) {
            // expected
        }
    }

    private fun sealedBatch(
        records: List<TelemetryRecord>,
        phone: RelayAuth.KeyPair,
        scooter: RelayAuth.KeyPair,
        batchId: ByteArray = ByteArray(16) { 9 },
        kind: com.olaha.sync.v1.BatchKind = com.olaha.sync.v1.BatchKind.BATCH_KIND_TELEMETRY,
    ): EncryptedBatch {
        val phoneId = ByteArray(16) { 3 }
        val kindNumber = if (kind == com.olaha.sync.v1.BatchKind.BATCH_KIND_GAP) {
            com.olaha.sync.v1.BatchKind.BATCH_KIND_GAP_VALUE
        } else {
            com.olaha.sync.v1.BatchKind.BATCH_KIND_TELEMETRY_VALUE
        }
        val header = BatchEnvelope.Header(
            envelopeVersion = BatchEnvelope.VERSION,
            scooterId = this.scooter.bytes,
            phoneId = phoneId,
            batchId = batchId,
            firstSequence = records.minOf { it.sequence },
            lastSequence = records.maxOf { it.sequence },
            kind = kindNumber,
        )
        val sealed = BatchEnvelope.encrypt(
            crypto = crypto,
            header = header,
            scooterIdentityPrivateKey = scooter.privateKey,
            phoneIdentityPublicKey = phone.publicKey,
            plaintext = DevEnvelope.encode(records),
        )
        return EncryptedBatch.newBuilder()
            .setBatchId(ByteString.copyFrom(batchId))
            .setScooterId(ByteString.copyFrom(this.scooter.bytes))
            .setPhoneId(ByteString.copyFrom(phoneId))
            .setFirstSequence(header.firstSequence)
            .setLastSequence(header.lastSequence)
            .setCiphertext(ByteString.copyFrom(sealed.toBytes()))
            .setEnvelopeVersion(BatchEnvelope.VERSION)
            .setKind(kind)
            .build()
    }

    @Test
    fun `v2 encrypted batch decrypts with the identity keys`() {
        val phone = RelayAuth.generateKeyPair()
        val scooter = RelayAuth.generateKeyPair()
        val sealed = sealedBatch(listOf(sample(14)), phone, scooter)

        val decoded = EnvelopeDecoder.decode(sealed, phone.privateKey, scooter.publicKey)

        assertEquals(1, decoded.size)
        assertEquals(14L, decoded[0].sequence)
        assertEquals(21.5, decoded[0].speedKmh!!, 0.0)
    }

    @Test
    fun `v2 encrypted batch fails closed when keys are missing or metadata is altered`() {
        val phone = RelayAuth.generateKeyPair()
        val scooter = RelayAuth.generateKeyPair()
        val sealed = sealedBatch(listOf(sample(14)), phone, scooter)

        // No pinned scooter identity key yet: do not store unverified data.
        expectThrows<RecordFormatException> {
            EnvelopeDecoder.decode(sealed, phone.privateKey, null)
        }
        // The relay cannot relabel the outer routing metadata.
        val altered = sealed.toBuilder().setLastSequence(99).build()
        expectThrows<RecordFormatException> {
            EnvelopeDecoder.decode(altered, phone.privateKey, scooter.publicKey)
        }
        // Nor can it swap the recipient.
        val wrongPhone = RelayAuth.generateKeyPair()
        expectThrows<RecordFormatException> {
            EnvelopeDecoder.decode(sealed, wrongPhone.privateKey, scooter.publicKey)
        }
    }
}
