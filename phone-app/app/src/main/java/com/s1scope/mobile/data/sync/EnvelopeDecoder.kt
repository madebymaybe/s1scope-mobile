package com.s1scope.mobile.data.sync

import com.olaha.protocol.DevEnvelope
import com.olaha.protocol.FieldValue
import com.olaha.protocol.RecordCodec
import com.olaha.protocol.RecordFormatException
import com.olaha.protocol.RecordPayload
import com.olaha.protocol.SampleFieldId
import com.olaha.protocol.TelemetryRecord
import com.olaha.sync.v1.EncryptedBatch
import com.s1scope.mobile.data.RideTrail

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

        /**
         * A numeric field, whichever numeric wire type it used. The node
         * normally sends F64 (SI doubles), but I64 is accepted so a future
         * integer encoding of the same signal is not silently dropped.
         */
        fun number(id: Int): Double? = when (val field = value(id)) {
            is FieldValue.F64 -> field.value
            is FieldValue.I64 -> field.value.toDouble()
            else -> null
        }

        /**
         * A numeric field like [number] but dropped when non-finite: a NaN /
         * infinite current, voltage or temperature must never reach the
         * ledger, where it would poison the estimator's sums (SQLite would
         * store NaN as NULL anyway, but the in-memory record must be clean
         * too). Absent / non-numeric fields stay null, as everywhere here.
         */
        fun finiteNumber(id: Int): Double? = number(id)?.takeIf { it.isFinite() }

        // GPS is a pair: a latitude without a usable longitude (or the
        // (0, 0) "no fix" default, or an out-of-range/non-finite value) is
        // stored as no location at all, never as half a point.
        val fix = RideTrail.validPoint(
            number(SampleFieldId.LATITUDE_DEG),
            number(SampleFieldId.LONGITUDE_DEG),
        )

        return SyncedRecord(
            scooterId = record.scooterId.bytes,
            sequence = record.sequence,
            kind = record.kind.code,
            monotonicNanos = record.monotonicNanos,
            wallClockMillis = record.wallClockMillis,
            payload = RecordCodec.encodeBody(record),
            speedKmh = number(SampleFieldId.SPEED_KMH),
            batteryPercent = number(SampleFieldId.BATTERY_PERCENT),
            packVoltage = number(SampleFieldId.PACK_VOLTAGE),
            // The node samples this inside the payload; without it a synced
            // ride can never show distance, average speed or efficiency.
            odometerKm = number(SampleFieldId.ODOMETER_KM),
            latitudeDeg = fix?.latitude,
            longitudeDeg = fix?.longitude,
            // Coulomb-counting inputs (protocol fields 9/27/30/19). Signs are
            // the protocol's: battery current positive while charging,
            // negative while discharging; charger output >= 0 while charging.
            // Absent on most delta records — the estimator forward-fills.
            batteryCurrentA = finiteNumber(SampleFieldId.BATTERY_CURRENT),
            chargingCurrentA = finiteNumber(SampleFieldId.CHARGING_CURRENT_A),
            chargingVoltageV = finiteNumber(SampleFieldId.CHARGING_VOLTAGE_V),
            packTemperatureC = finiteNumber(SampleFieldId.PACK_TEMPERATURE_C),
        )
    }
}
