package com.s1scope.mobile.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncStoreDedupeTest {

    private val scooter = ByteArray(16) { (it + 1).toByte() }

    private fun record(sequence: Long, id: ByteArray = scooter): SyncedRecord = SyncedRecord(
        scooterId = id,
        sequence = sequence,
        kind = 1,
        monotonicNanos = sequence,
        wallClockMillis = sequence * 1000,
        payload = byteArrayOf(sequence.toByte()),
    )

    @Test
    fun `re-inserting the same record is a duplicate`() {
        val store = InMemorySyncStore()
        val first = store.recordBatch(listOf(record(1), record(2)))
        assertEquals(2, first.inserted)
        assertEquals(2, first.watermarks.single().throughSequence)

        val second = store.recordBatch(listOf(record(1), record(2)))
        assertEquals(0, second.inserted)
        assertEquals(2, second.duplicates)
        assertEquals(2, store.storedCount())
        // No new ack-worthy watermark.
        assertEquals(2, second.watermarks.single().throughSequence)
    }

    @Test
    fun `duplicates inside one batch collapse`() {
        val store = InMemorySyncStore()
        val result = store.recordBatch(listOf(record(3), record(3), record(3)))
        assertEquals(1, result.inserted)
        assertEquals(2, result.duplicates)
    }

    @Test
    fun `same sequence on another scooter is not a duplicate`() {
        val store = InMemorySyncStore()
        val other = ByteArray(16) { 0x7f }
        val result = store.recordBatch(listOf(record(1), record(1, other)))
        assertEquals(2, result.inserted)
        assertEquals(0, result.duplicates)
        assertEquals(2, result.watermarks.size)
    }

    @Test
    fun `watermark does not pass a hole`() {
        val store = InMemorySyncStore()
        store.recordBatch(listOf(record(1), record(2), record(4)))
        assertEquals(2, store.watermark(scooter))
        store.recordBatch(listOf(record(3)))
        assertEquals(4, store.watermark(scooter))
    }

    @Test
    fun `gap rows dedupe and are counted separately from the watermark`() {
        val store = InMemorySyncStore()
        val gap = SyncGap(Hex.encode(scooter), 5, 9, "relay_ttl_expired", 1)
        assertTrue(store.recordGap(gap))
        assertFalse(store.recordGap(gap))
        assertEquals(1, store.gapCount())
        assertEquals(0, store.watermark(scooter))
    }
}
