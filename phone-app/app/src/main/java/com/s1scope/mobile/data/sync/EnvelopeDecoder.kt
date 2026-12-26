package com.s1scope.mobile.data.sync

import com.olaha.protocol.BatchEnvelope
import com.olaha.protocol.DevEnvelope
import com.olaha.protocol.FieldValue
import com.olaha.protocol.RecordCodec
import com.olaha.protocol.RecordFormatException
import com.olaha.protocol.RecordPayload
import com.olaha.protocol.SampleFieldId
import com.olaha.protocol.SodiumCrypto
import com.olaha.protocol.TelemetryRecord
import com.olaha.sync.v1.EncryptedBatch
import com.s1scope.mobile.data.RideTrail

/**
 * Turns one relay batch into storable records.
 *
 * Two envelope versions are accepted:
 *
 * - [BatchEnvelope.VERSION] (v2): end-to-end authenticated encryption
 *   ([BatchEnvelope]) under the scooter/phone identity keys. The outer
 *   routing metadata is authenticated as AEAD associated data, so the relay
 *   cannot alter it, and the relay never sees the plaintext.
 * - [DevEnvelope.VERSION]: the legacy plaintext development envelope, still
 *   accepted while a not-yet-updated node has not switched to v2. It is NOT
 *   confidential and NOT authentic; when no v2 batches are expected this is
 *   only a transition path.
 *
 * Anything else is rejected. A v2 batch without the identity keys (phone key
 * or the pinned scooter identity public key) fails closed rather than being
 * stored unverified.
 */
object EnvelopeDecoder {
    private val crypto: SodiumCrypto by lazy { SodiumCrypto() }

    fun decode(
        batch: EncryptedBatch,
        phoneIdentityPrivateKey: ByteArray? = null,
        scooterIdentityPublicKey: ByteArray? = null,
    ): List<SyncedRecord> {
        val plaintext = when (batch.envelopeVersion) {
            DevEnvelope.VERSION -> batch.ciphertext.toByteArray()
            BatchEnvelope.VERSION -> decryptV2(batch, phoneIdentityPrivateKey, scooterIdentityPublicKey)
            else -> throw RecordFormatException("unsupported envelope version ${batch.envelopeVersion}")
        }
        return DevEnvelope.decode(plaintext).map(::toSyncedRecord)
    }

    private fun decryptV2(
        batch: EncryptedBatch,
        phoneIdentityPrivateKey: ByteArray?,
        scooterIdentityPublicKey: ByteArray?,
    ): ByteArray {
        val phoneKey = phoneIdentityPrivateKey
            ?: throw RecordFormatException("encrypted batch but the phone identity key is unavailable")
        val scooterKey = scooterIdentityPublicKey
            ?: throw RecordFormatException(
                "encrypted batch but the scooter identity key is not pinned yet",
            )
        return try {
            val header = BatchEnvelope.Header(
                envelopeVersion = batch.envelopeVersion,
                scooterId = batch.scooterId.toByteArray(),
                phoneId = batch.phoneId.toByteArray(),
                batchId = batch.batchId.toByteArray(),
                firstSequence = batch.firstSequence,
                lastSequence = batch.lastSequence,
                kind = batch.kindValue,
            )
            BatchEnvelope.decrypt(
                crypto = crypto,
                header = header,
                phoneIdentityPrivateKey = phoneKey,
                scooterIdentityPublicKey = scooterKey,
                envelopeBytes = batch.ciphertext.toByteArray(),
            )
        } catch (error: RecordFormatException) {
            throw error
        } catch (error: Exception) {
            // Authentication failure or a malformed envelope/header: never
            // include key or ciphertext material in the message.
            throw RecordFormatException(
                "batch envelope authentication failed (${error.javaClass.simpleName})",
            )
        }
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
