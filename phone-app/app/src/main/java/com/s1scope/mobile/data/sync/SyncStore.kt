package com.s1scope.mobile.data.sync

import com.s1scope.mobile.data.ScooterState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Durable side of the sync loop.
 *
 * Implementations must make [recordBatch] atomic: it returns only after every
 * accepted record and the advanced watermark are committed. The client sends a
 * [com.olaha.sync.v1.StoredAck] only after this call returns.
 */
interface SyncStore {
    fun recordBatch(records: List<SyncedRecord>): BatchStoreResult

    /** Records an advisory gap; returns false when it was already known. */
    fun recordGap(gap: SyncGap): Boolean

    fun gaps(limit: Int = MAX_GAPS): List<SyncGap>

    fun gapCount(): Int

    fun watermark(scooterId: ByteArray): Long

    fun syncedSummaries(): List<SyncedSummary>

    /** Records durably stored for one scooter (hex id, case-insensitive). */
    fun syncedRecordCount(scooterIdHex: String): Int

    /**
     * Sequence of the [offset]-th stored record of one scooter in ascending
     * sequence order (0-based), or null when fewer records exist. Lets a
     * capped history read start at the newest window instead of the oldest.
     */
    fun syncedRecordSequenceAt(scooterIdHex: String, offset: Int): Long?

    /**
     * One ascending page of a scooter's records after [afterSequence], for the
     * history detail. Callers page with the last returned sequence so a large
     * backlog never becomes one huge list.
     */
    fun syncedRecords(
        scooterIdHex: String,
        afterSequence: Long = Long.MIN_VALUE,
        limit: Int = DEFAULT_PAGE_SIZE,
    ): List<SyncedSample>

    /**
     * The most recently stored synced record across all scooters (by phone
     * receipt time), or null when nothing is stored. Used as the home-screen
     * "last synced" fallback when no live or last-known state is available.
     */
    fun latestSyncedSample(): LatestSyncedSample?

    companion object {
        const val MAX_GAPS = 100

        /** One source of truth for the detail paging size. */
        const val DEFAULT_PAGE_SIZE = SyncedHistoryPaging.PAGE_SIZE
    }
}

/**
 * App-facing repository over the durable sync ledger. The client consumes it as
 * a [SyncStore] on its own IO dispatcher; the suspend queries are for the UI.
 */
class SyncRepository(private val store: SyncStore) : SyncStore by store {
    suspend fun gapsOnIo(limit: Int = SyncStore.MAX_GAPS): List<SyncGap> =
        withContext(Dispatchers.IO) { store.gaps(limit) }

    suspend fun summariesOnIo(): List<SyncedSummary> =
        withContext(Dispatchers.IO) { store.syncedSummaries() }

    suspend fun recordCountOnIo(scooterIdHex: String): Int =
        withContext(Dispatchers.IO) { store.syncedRecordCount(scooterIdHex) }

    suspend fun sequenceAtOnIo(scooterIdHex: String, offset: Int): Long? =
        withContext(Dispatchers.IO) { store.syncedRecordSequenceAt(scooterIdHex, offset) }

    suspend fun recordsOnIo(
        scooterIdHex: String,
        afterSequence: Long,
        limit: Int,
    ): List<SyncedSample> =
        withContext(Dispatchers.IO) { store.syncedRecords(scooterIdHex, afterSequence, limit) }

    suspend fun latestSyncedSampleOnIo(): LatestSyncedSample? =
        withContext(Dispatchers.IO) { store.latestSyncedSample() }
}

/**
 * One synced record plus the phone wall-clock time it was stored
 * (`received_at`), which is what the home screen ages in "Last synced · …".
 */
data class LatestSyncedSample(
    val scooterIdHex: String,
    val sample: SyncedSample,
    val receivedAtMillis: Long,
)

/**
 * Presentation snapshot of the newest synced record: only the fields the
 * ledger stores are populated (plus the GPS pair), so the home screen can
 * show SOC, voltage, odometer, temperatures and location without a live
 * connection. Fields the ledger does not keep stay null.
 */
fun LatestSyncedSample.toScooterState(): ScooterState =
    ScooterState(
        batteryPercent = sample.batteryPercent,
        batteryCurrent = sample.batteryCurrentA,
        chargingCurrentA = sample.chargingCurrentA,
        chargingVoltageV = sample.chargingVoltageV,
        speedKmh = sample.speedKmh,
        packVoltage = sample.packVoltage,
        packTemperatureC = sample.packTemperatureC,
        odometerKm = sample.odometerKm,
        latitude = sample.latitudeDeg,
        longitude = sample.longitudeDeg,
    )
