package com.s1scope.mobile.data.sync

import com.olaha.protocol.DevEnvelope
import com.olaha.protocol.FieldValue
import com.olaha.protocol.RecordCodec
import com.olaha.protocol.RecordFormatException
import com.olaha.protocol.RecordPayload
import com.olaha.protocol.SampleFieldId
import com.olaha.protocol.TelemetryRecord
import com.olaha.sync.v1.EncryptedBatch

/**
 * Turns one relay batch into storable records.
 *
 * Only the development plaintext envelope exists today, so this decodes
 * [DevEnvelope] and rejects any other envelope version. It never pretends the
 * result is authenticated: the relay is routing-only and the end-to-end
 * envelope is pending the security review.
 */
object EnvelopeDecoder {

    fun decode(batch: EncryptedBatch): List<SyncedRecord> {
        if (batch.envelopeVersion != DevEnvelope.VERSION) {
            throw RecordFormatException("unsupported envelope version ${batch.envelopeVersion}")
        }
        return DevEnvelope.decode(batch.ciphertext.toByteArray()).map(::toSyncedRecord)
    }

    fun toSyncedRecord(record: TelemetryRecord): SyncedRecord {
        val fields = (record.payload as? RecordPayload.Sample)?.fields.orEmpty()
        fun value(id: Int): FieldValue? = fields.firstOrNull { it.id == id }?.value
        fun f64(id: Int): Double? = (value(id) as? FieldValue.F64)?.value

        return SyncedRecord(
            scooterId = record.scooterId.bytes,
            sequence = record.sequence,
            kind = record.kind.code,
            monotonicNanos = record.monotonicNanos,
            wallClockMillis = record.wallClockMillis,
            payload = RecordCodec.encodeBody(record),
            speedKmh = f64(SampleFieldId.SPEED_KMH),
            batteryPercent = f64(SampleFieldId.BATTERY_PERCENT),
            packVoltage = f64(SampleFieldId.PACK_VOLTAGE),
        )
    }
}
