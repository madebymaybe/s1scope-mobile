package com.s1scope.mobile.data.sync

import com.google.protobuf.ByteString
import com.olaha.protocol.DevEnvelope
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
}
