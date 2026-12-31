package com.s1scope.mobile.data.sync

import com.s1scope.mobile.data.RideTrail

/**
 * JVM stand-in for the Android ledger with the same contract: records are keyed
 * by (scooter_id, sequence), duplicates are ignored, and the watermark only
 * moves across a contiguous run. `recordBatch` also mirrors the production
 * ordering guarantee by completing only after the records are visible.
 */
class InMemorySyncStore(
    /** Shared with the fake relay so ack-after-store ordering is observable. */
    val events: MutableList<String> = mutableListOf(),
    /** Clock for the `received_at` receipt time the latest-synced query uses. */
    private val clock: () -> Long = System::currentTimeMillis,
) : SyncStore {
    private val records = LinkedHashMap<String, SyncedRecord>()
    private val receivedAt = HashMap<String, Long>()
    private val watermarks = HashMap<String, Long>()
    private val gapRows = LinkedHashMap<String, SyncGap>()

    var failNextBatch = false
    var batchCalls = 0
        private set
    var lastEvent: String? = null
        private set

    override fun recordBatch(records: List<SyncedRecord>): BatchStoreResult {
        batchCalls++
        if (failNextBatch) {
            failNextBatch = false
            events += "batch-failed"
            throw IllegalStateException("storage failed")
        }
        var inserted = 0
        val scooters = LinkedHashMap<String, ByteArray>()
        // Oldest sequence each scooter already held before this batch.
        val oldestBefore = records
            .map { Hex.encode(it.scooterId) }
            .distinct()
            .associateWith { hex ->
                this.records.values
                    .filter { Hex.encode(it.scooterId) == hex }
                    .map { it.sequence }
                    .minOrNull()
            }
        for (record in records) {
            val hex = Hex.encode(record.scooterId)
            val key = "$hex:${record.sequence}"
            if (this.records.putIfAbsent(key, record) == null) {
                inserted++
                receivedAt[key] = clock()
            }
            scooters.putIfAbsent(hex, record.scooterId)
        }
        val result = scooters.map { (hex, id) ->
            val stored = watermarks[hex] ?: 0L
            val sequences = this.records.values
                .filter { Hex.encode(it.scooterId) == hex }
                .map { it.sequence }
            // Mirrors RideDatabase.advanceWatermark: only a ledger that
            // already held records (a restored history) seeds from its oldest
            // stored record; a fresh ledger keeps the strict from-1 walk.
            val seed = if (oldestBefore[hex] != null) sequences.minOrNull() else null
            val from = ContiguousWatermark.seedFrom(stored, seed)
            val next = ContiguousWatermark.advance(from, sequences)
            if (next != from) watermarks[hex] = next
            ScooterWatermark(id, next)
        }
        lastEvent = "stored:$inserted"
        events += lastEvent!!
        return BatchStoreResult(inserted, records.size - inserted, result)
    }

    override fun recordGap(gap: SyncGap): Boolean {
        val key = "${gap.scooterIdHex}:${gap.firstSequence}:${gap.lastSequence}:${gap.reason}"
        val added = gapRows.putIfAbsent(key, gap) == null
        if (added) events += "gap:${gap.firstSequence}-${gap.lastSequence}"
        return added
    }

    override fun gaps(limit: Int): List<SyncGap> = gapRows.values.toList().take(limit)

    override fun gapCount(): Int = gapRows.size

    override fun watermark(scooterId: ByteArray): Long = watermarks[Hex.encode(scooterId)] ?: 0L

    override fun syncedSummaries(): List<SyncedSummary> =
        records.values.groupBy { Hex.encode(it.scooterId) }.map { (hex, rows) ->
            SyncedSummary(
                scooterIdHex = hex,
                recordCount = rows.size,
                firstSequence = rows.minOf { it.sequence },
                lastSequence = rows.maxOf { it.sequence },
                earliestWallClockMillis = rows.minOf { it.wallClockMillis },
                latestWallClockMillis = rows.maxOf { it.wallClockMillis },
            )
        }

    override fun syncedRecordCount(scooterIdHex: String): Int =
        records.values.count { Hex.encode(it.scooterId).equals(scooterIdHex, ignoreCase = true) }

    override fun syncedRecordSequenceAt(scooterIdHex: String, offset: Int): Long? {
        if (offset < 0) return null
        return records.values
            .filter { Hex.encode(it.scooterId).equals(scooterIdHex, ignoreCase = true) }
            .map { it.sequence }
            .sorted()
            .getOrNull(offset)
    }

    override fun syncedRecords(
        scooterIdHex: String,
        afterSequence: Long,
        limit: Int,
    ): List<SyncedSample> =
        records.values
            .filter {
                Hex.encode(it.scooterId).equals(scooterIdHex, ignoreCase = true) &&
                    it.sequence > afterSequence
            }
            .sortedBy { it.sequence }
            .take(limit)
            .map { it.toSyncedSample() }

    override fun latestSyncedSample(): LatestSyncedSample? {
        val key = records.keys.maxWithOrNull(
            compareBy<String> { receivedAt[it] ?: 0L }.thenBy { key ->
                records.getValue(key).sequence
            },
        ) ?: return null
        val record = records.getValue(key)
        return LatestSyncedSample(
            scooterIdHex = key.substringBefore(':'),
            sample = record.toSyncedSample(),
            receivedAtMillis = receivedAt[key] ?: 0L,
        )
    }

    // Mirrors the Android ledger: coordinates re-validated as a pair on read.
    private fun SyncedRecord.toSyncedSample(): SyncedSample {
        val (latitudeDeg, longitudeDeg) =
            RideTrail.sanitizedPair(latitudeDeg, longitudeDeg)
        return SyncedSample(
            sequence = sequence,
            recordedAt = wallClockMillis,
            speedKmh = speedKmh,
            batteryPercent = batteryPercent,
            packVoltage = packVoltage,
            odometerKm = odometerKm,
            latitudeDeg = latitudeDeg,
            longitudeDeg = longitudeDeg,
            batteryCurrentA = batteryCurrentA,
            chargingCurrentA = chargingCurrentA,
            chargingVoltageV = chargingVoltageV,
            packTemperatureC = packTemperatureC,
        )
    }

    /**
     * Test seam: makes [records] present as a restored history would be —
     * stored with no watermark row. The next [recordBatch] exercises the
     * missing-watermark seeding path.
     */
    fun preloadAsRestored(records: List<SyncedRecord>) {
        for (record in records) {
            val hex = Hex.encode(record.scooterId)
            this.records.putIfAbsent("$hex:${record.sequence}", record)
        }
    }

    fun storedCount(): Int = records.size
}
