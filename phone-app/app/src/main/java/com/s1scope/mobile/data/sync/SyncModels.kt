package com.s1scope.mobile.data.sync

/**
 * One telemetry record decoded from a relay batch, ready for durable storage.
 *
 * [payload] is the canonical record body ([com.olaha.protocol.RecordCodec.encodeBody])
 * so nothing is lost even when this app does not understand a field yet. The
 * flattened columns are convenience copies for the history UI.
 *
 * [odometerKm] is decoded from the node's sample payload
 * ([com.olaha.protocol.SampleFieldId.ODOMETER_KM]); it is the input the ride
 * distance, average speed and efficiency summaries need. It stays null for a
 * record whose payload did not carry the odometer (delta encoding only sends
 * changed fields) or for rows stored before the ledger had the column.
 *
 * [latitudeDeg]/[longitudeDeg] are decoded the same way from
 * [com.olaha.protocol.SampleFieldId.LATITUDE_DEG] /
 * [com.olaha.protocol.SampleFieldId.LONGITUDE_DEG] and validated as a pair by
 * the decoder (see `RideTrail` in the data package): both are set only for a
 * finite, in-range fix that is not `(0, 0)`, otherwise both stay null — a
 * record that carried only one coordinate, or a bogus one, stores no location
 * rather than half a position. They are the trail points of a synced ride.
 *
 * [batteryCurrentA], [chargingCurrentA], [chargingVoltageV] and
 * [packTemperatureC] are the flattened inputs of the coulomb-counting battery
 * estimator (`BatteryHealthEstimator` in the data package), decoded from
 * protocol fields 9 / 27 / 30 / 19. Sign conventions are the protocol's
 * (see `SampleFieldId` there): battery current is positive while charging and
 * negative while discharging; charger output current/voltage are >= 0 while
 * charging. Like every flattened field they stay null when the delta-encoded
 * payload did not carry them on this record; the estimator forward-fills.
 */
data class SyncedRecord(
    val scooterId: ByteArray,
    val sequence: Long,
    val kind: Int,
    val monotonicNanos: Long,
    val wallClockMillis: Long,
    val payload: ByteArray,
    val speedKmh: Double? = null,
    val batteryPercent: Double? = null,
    val packVoltage: Double? = null,
    val odometerKm: Double? = null,
    val latitudeDeg: Double? = null,
    val longitudeDeg: Double? = null,
    /** Pack current, + charging / − discharging (protocol field 9). */
    val batteryCurrentA: Double? = null,
    /** Charger output current, >= 0 while charging (protocol field 27). */
    val chargingCurrentA: Double? = null,
    /** Charger output voltage (protocol field 30). */
    val chargingVoltageV: Double? = null,
    /** Pack temperature in °C (protocol field 19). */
    val packTemperatureC: Double? = null,
)

/** Contiguous, durably stored watermark for one scooter. */
data class ScooterWatermark(
    val scooterId: ByteArray,
    val throughSequence: Long,
)

/** Outcome of storing one decoded batch. */
data class BatchStoreResult(
    val inserted: Int,
    val duplicates: Int,
    val watermarks: List<ScooterWatermark>,
)

/**
 * An advisory relay gap. It is recorded for display only: it never advances a
 * watermark and never asserts loss (ADR-0004).
 */
data class SyncGap(
    val scooterIdHex: String,
    val firstSequence: Long,
    val lastSequence: Long,
    val reason: String,
    val receivedAt: Long,
)

/** Aggregated synced history per scooter for the history screen. */
data class SyncedSummary(
    val scooterIdHex: String,
    val recordCount: Int,
    val firstSequence: Long,
    val lastSequence: Long,
    val earliestWallClockMillis: Long,
    val latestWallClockMillis: Long,
)

/** [ERROR] is a terminal relay/config problem that retrying does not fix. */
enum class SyncPhase { DISABLED, CONNECTING, AUTHENTICATING, SYNCING, BACKOFF, STOPPED, ERROR }

/** Why the client is reconnecting; drives the friendly state on the relay screen. */
enum class ReconnectReason { NETWORK_CHANGE, DISCOVERY_CHANGED, STREAM_ENDED, TRANSIENT_ERROR, SUPERSEDED }

/**
 * Observable sync status. [lastThroughSequence] is the highest watermark this
 * phone has acknowledged in the current process; [gapCount] counts recorded
 * advisory gaps, not losses.
 *
 * [lastError] is a friendly, user-facing message for a terminal problem only.
 * Transient reconnect states are described by [reconnectReason], and the
 * technical detail of every failure goes to the log, never to this state.
 *
 * [transportKind], [endpointHost] and [endpointPort] describe the endpoint of
 * the current (or most recent) attempt, e.g. the local scooter on
 * `192.168.29.93:50052` or the relay fallback. They are retained through
 * backoff so the screen keeps naming the endpoint it is retrying. The API
 * key is never part of the status.
 */
data class SyncStatus(
    val running: Boolean = false,
    val connected: Boolean = false,
    val phase: SyncPhase = SyncPhase.DISABLED,
    val lastError: String? = null,
    val reconnectReason: ReconnectReason? = null,
    val consecutiveFailures: Int = 0,
    val nextRetryInMs: Long? = null,
    /** Wall-clock deadline of the next retry, for the UI countdown. */
    val retryAtMillis: Long? = null,
    val batchesReceived: Long = 0,
    val recordsStored: Long = 0,
    val duplicates: Long = 0,
    val acksSent: Long = 0,
    val lastThroughSequence: Long = 0,
    val gapsRecorded: Long = 0,
    val gapCount: Int = 0,
    val decodeErrors: Long = 0,
    /** Live-telemetry frames accepted for display (ephemeral; never stored or acked). */
    val liveFramesReceived: Long = 0,
    /** Live frames dropped for an unsupported `payload_version`. */
    val liveUnsupportedVersion: Long = 0,
    /** Live frames dropped because their scooter id did not match the frame. */
    val liveScooterMismatches: Long = 0,
    /** Live frames dropped as stale or out-of-order at receipt. */
    val liveStaleIgnored: Long = 0,
    val transportKind: SyncTransportKind? = null,
    val endpointHost: String? = null,
    val endpointPort: Int? = null,
) {
    /** `Local scooter · 192.168.29.93:50052` / `Relay · 95.135.166.158:50051`, or null before any attempt. */
    val transportLabel: String?
        get() {
            val kind = transportKind ?: return null
            val host = endpointHost?.takeIf { it.isNotBlank() }
            val port = endpointPort
            return when {
                host != null && port != null -> "${kind.label} · $host:$port"
                host != null -> "${kind.label} · $host"
                else -> kind.label
            }
        }
}
