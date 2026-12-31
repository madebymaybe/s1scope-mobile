package com.s1scope.mobile.data.sync

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A restored ledger starts at a non-1 sequence. The in-memory store mirrors
 * RideDatabase.advanceWatermark: without seeding from the oldest stored
 * record the watermark stayed 0 and the phone never acknowledged anything.
 */
class WatermarkSeedingTest {

    private val scooterId = ByteArray(16) { 7 }

    private fun record(sequence: Long) = SyncedRecord(
        scooterId = scooterId,
        sequence = sequence,
        kind = 1,
        monotonicNanos = sequence * 10,
        wallClockMillis = sequence * 1000,
        payload = byteArrayOf(1),
    )

    @Test
    fun `a restored ledger without a prefix advances the watermark and acks`() {
        val store = InMemorySyncStore()
        val records = (64_589L..64_591L).map(::record)
        // The restore put records in the ledger without a watermark row.
        store.preloadAsRestored(records)

        val first = store.recordBatch(records)

        assertEquals(0, first.inserted)
        assertEquals(64_591L, first.watermarks.single().throughSequence)
        assertEquals(64_591L, store.watermark(scooterId))

        // A further redelivered duplicate batch still reports the watermark,
        // so the client sends an ack instead of computing ackThrough == 0.
        val duplicate = store.recordBatch(records)
        assertEquals(0, duplicate.inserted)
        assertEquals(64_591L, duplicate.watermarks.single().throughSequence)
    }

    @Test
    fun `a fresh ledger starting above sequence one still refuses to ack across the hole`() {
        val store = InMemorySyncStore()
        // No restored history: sequence 2 alone with 1 missing is a real hole.
        val result = store.recordBatch(listOf(record(2)))
        assertEquals(1, result.inserted)
        assertEquals(0L, result.watermarks.single().throughSequence)
        assertEquals(0L, store.watermark(scooterId))
    }
}
